/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.marketdata.ResumingMarketDataClient;
import com.soliscode.market.test.marketdata.SlotForwarder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 (criterion 10) — the multi-host failure scenarios of F-036 (`requirements.md`,
/// "Multi-host failure scenarios"), against a venue the orchestrator deploys, its matching layer an
/// Aeron Cluster of three members, one per host (ADR 041). Each scenario deploys a fresh venue,
/// runs a steady two-sided order flow ([OrderFlow]) through the failure, and requires that no order
/// sent while the venue could take it is lost or rejected, that no fill is reported twice, and that
/// each order's reports arrive in order.
///
/// The F-036 scenarios, and where each runs:
///
/// - Primary host (host-1) total loss: [#theLeadersHostIsLostANewLeaderTakesTheFlow] (the matching
///   leader's host), and [#theSessionsHostIsLostTheColdSpareTakesTheFlow] (Topology D: the session's).
/// - Standby host total loss, and arbiter (etcd-only) host loss:
///   [#aFollowersHostIsLostTheFlowGoesOn]; every host runs a member, and the cluster keeps its majority.
/// - Matching primary OOM: [#aMatchingMemberCrashesItsAgentRestartsItAndItRejoins] (`kill -9`; the
///   agent restarts it).
/// - Matching primary GC pause beyond the lease TTL:
///   [#theLeaderStallsBeyondItsHeartbeatAndRejoinsAsAFollower] (`SIGSTOP` past the heartbeat timeout).
/// - Session-1 crash: [#theSessionProcessCrashesItsAgentRestartsIt] (C), and
///   [#theSessionsHostIsLostTheColdSpareTakesTheFlow] (D); with the sessions replicated (T-0269),
///   [#theSessionsHostIsLostTheSpareResumesItsSessions]: the participants' sessions continue.
/// - Coordinator crash: [#theCoordinatorCrashesTheFlowGoesOn].
/// - Sequencer primary crash: none; a cluster's log is its sequencer (ADR 041).
///
/// Not run here: network partitions and inter-region scenarios (T-0092 leaves out network emulation;
/// every host is this machine); disk-full, file-descriptor and etcd-disk exhaustion (they need
/// filesystem quotas the test machine does not give); an etcd member crash (the tests run one etcd);
/// a market-data primary crash: the scaled-out market-data layer (T-0266) has no primary;
/// [#aMarketDataProcessCrashesTheSpareTakesItsSlotAndItsSessionsResume] is the crash of one of its
/// processes.
///
/// Nightly only (`mvn -pl market-system-tests test -Pnightly`): each scenario deploys a venue.
@Tag("nightly")
class ChaosScenariosNightlyTest {

    private static final Logger LOG = LoggerFactory.getLogger(ChaosScenariosNightlyTest.class);

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration FIX_LOGON_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration FLOW_INTERVAL = Duration.ofMillis(20);
    private static final Duration SETTLE = Duration.ofSeconds(5);
    /// Longer than the overlay's leader heartbeat timeout (2 s), so the followers elect another.
    private static final Duration STALL = Duration.ofSeconds(6);

    private static final List<String> TOPOLOGY_C = TopologyCSystemTest.VENUE_PROCESSES;
    private static final List<String> TOPOLOGY_D = List.of("host-1:session-active", "host-1:admin-active",
        "host-1:matching-member", "host-2:matching-member", "host-2:session-cold-spare",
        "host-3:matching-member", "host-3:market-data-primary", "host-3:market-data-standby");

    /// T-0266: the venue of the market-data layer scenario.
    private static final List<String> MARKET_DATA_LAYER = List.of("host-1:session-active", "host-1:admin-active",
        "host-1:matching-member", "host-2:matching-member", "host-3:matching-member", "host-1:market-data-0",
        "host-2:market-data-1", "host-3:market-data-2", "host-1:market-data-3");

    private final Path workDir = Path.of("/tmp/chaos-orchestrated");
    private final List<MediaDriver> drivers = new ArrayList<>();
    private final List<ArtioFixTestClient> clients = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;
    private List<String> processes = TOPOLOGY_C;
    private Map<String, Long> pids = Map.of();
    private int orderEntryPort;
    private @Nullable MediaDriver clientDriverForFlow;

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
    }

    @AfterEach
    void teardown() {
        for (final ArtioFixTestClient client : clients) {
            try { client.stop(); } catch (final RuntimeException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            OrchestratedVenue.stopAll(fixture, processes);
            fixture.close();
        }
        // Processes whose agent a scenario killed are killed here.
        pids.values().forEach(OrchestratedVenue::kill);
        drivers.forEach(MediaDriver::close);
        // The test instance is shared by the scenarios (the suite's per-class lifecycle): each
        // starts with nothing of the one before.
        clients.clear();
        drivers.clear();
        orchestrator = null;
        clientDriverForFlow = null;
        pids = Map.of();
        processes = TOPOLOGY_C;
    }

    @Test
    @DisplayName("the leaders host is lost a new leader takes the flow")
    void theLeadersHostIsLostANewLeaderTakesTheFlow() throws Exception {
        OrchestratorProcessFixture fixture = deployTopologyC();
        OrderFlow flow = flow("leader-host");
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        String host = leaderHost();
        LOG.info("Chaos: losing {}, the matching leader's host", host);
        fixture.killAgent(host);
        OrchestratedVenue.kill(pid(host + ":matching-member"));
        LockSupport.parkNanos(Duration.ofSeconds(10).toNanos());

        assertUnharmed(flow, 0, "the leader's host lost");
        assertThat(leaderHost()).as("a new leader").isNotEqualTo(host);
    }

    @Test
    @DisplayName("a followers host is lost the flow goes on")
    void aFollowersHostIsLostTheFlowGoesOn() throws Exception {
        OrchestratorProcessFixture fixture = deployTopologyC();
        OrderFlow flow = flow("follower-host");
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        String leader = leaderHost();
        String host = leader.equals("host-3") ? "host-2" : "host-3";
        LOG.info("Chaos: losing {}, a follower's host (the leader is on {})", host, leader);
        fixture.killAgent(host);
        for (final String process : processes) {
            if (process.startsWith(host + ":")) {
                OrchestratedVenue.kill(pid(process));
            }
        }
        LockSupport.parkNanos(Duration.ofSeconds(10).toNanos());

        assertUnharmed(flow, 0, "a follower's host lost");
        assertThat(leaderHost()).as("the leader stays").isEqualTo(leader);
    }

    @Test
    @DisplayName("a matching member crashes its agent restarts it and it rejoins")
    void aMatchingMemberCrashesItsAgentRestartsItAndItRejoins() throws Exception {
        deployTopologyC();
        OrderFlow flow = flow("member-crash");
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        String host = leaderHost();
        LOG.info("Chaos: the matching member on {} (the leader) crashes", host);
        OrchestratedVenue.kill(pid(host + ":matching-member"));
        // Its agent restarts it; it rejoins as a follower and catches up.
        awaitRole(host, "FOLLOWER", DEPLOY_TIMEOUT);
        LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());

        assertUnharmed(flow, 0, "a matching member crashed and was restarted");
    }

    @Test
    @DisplayName("the leader stalls beyond its heartbeat and rejoins as a follower")
    void theLeaderStallsBeyondItsHeartbeatAndRejoinsAsAFollower() throws Exception {
        deployTopologyC();
        OrderFlow flow = flow("leader-stall");
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        String host = leaderHost();
        long pid = pid(host + ":matching-member");
        LOG.info("Chaos: the leader on {} (pid {}) stalls for {}, as in a long GC pause", host, pid, STALL);
        signal("STOP", pid);
        try {
            LockSupport.parkNanos(STALL.toNanos());
        } finally {
            signal("CONT", pid);
        }
        awaitRole(host, "FOLLOWER", DEPLOY_TIMEOUT);
        LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());

        assertUnharmed(flow, 0, "the leader stalled past its heartbeat timeout");
    }

    @Test
    @DisplayName("the session process crashes its agent restarts it")
    void theSessionProcessCrashesItsAgentRestartsIt() throws Exception {
        deployTopologyC();
        OrderFlow flow = flow("session-crash");
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        LOG.info("Chaos: the session process crashes");
        OrchestratedVenue.kill(pid("host-1:session-active"));
        OrchestratedVenue.awaitNotListening(orderEntryPort, FIX_LOGON_TIMEOUT);
        // Its agent restarts it; the clients log on again and the flow goes on through them.
        OrchestratedVenue.awaitListening(orderEntryPort, DEPLOY_TIMEOUT);
        flow.switchTo(client("TESTOE1", drivers.get(0)), client("TESTOE2", drivers.get(0)));
        int from = flow.sent();
        LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());

        assertUnharmed(flow, from, "the session process crashed and was restarted");
    }

    @Test
    @DisplayName("the sessions host is lost the cold spare takes the flow")
    void theSessionsHostIsLostTheColdSpareTakesTheFlow() throws Exception {
        OrchestratorProcessFixture fixture = deployTopologyD();
        OrderFlow flow = flow("session-host");
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        LOG.info("Chaos: losing host-1's session process; the operator binds the cold spare on host-2");
        flow.hold();
        OrchestratedVenue.stopProcess(fixture, "host-1", "session-active");
        OrchestratedVenue.awaitNotListening(orderEntryPort, FIX_LOGON_TIMEOUT);
        OrchestratedVenue.post(fixture.coordinatorBaseUrl() + "/coordinator/v1/session/bind",
            "{\"region\":\"us-east-test\",\"activeHostId\":\"host-2\",\"operator\":\"chaos\"}",
            fixture.bearerToken());
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_LOGON_TIMEOUT);
        flow.switchTo(client("TESTOE1", drivers.get(1)), client("TESTOE2", drivers.get(1)));
        int from = flow.sent();
        LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());

        assertUnharmed(flow, from, "the session's host lost, the cold spare bound");
    }

    /// T-0269 (ADR 043): the session's host is lost mid-flow (its agent and every process on it,
    /// `kill -9`) and the cold spare, which followed the active's session journal, takes the sessions
    /// over. The participants log on again without resetting their sequence numbers; every report
    /// arrives, any repeat marked `PossDupFlag=Y` or `PossResend=Y` ([ResumingOrderFlow]).
    @Test
    @DisplayName("the sessions host is lost the spare resumes its sessions")
    void theSessionsHostIsLostTheSpareResumesItsSessions() throws Exception {
        for (int i = 1; i <= 3; i++) {
            drivers.add(OrchestratedVenue.launchDriver("chaos-resume-host-" + i));
        }
        processes = SessionFailoverSystemTest.VENUE_PROCESSES;
        orderEntryPort = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = SessionFailoverSystemTest.deploy(workDir, orderEntryPort, drivers);
        orchestrator = fixture;
        pids = OrchestratedVenue.pids(fixture, processes);
        try (ResumingOrderFlow trading = new ResumingOrderFlow("localhost", orderEntryPort, "AAPL",
                FLOW_INTERVAL, FIX_LOGON_TIMEOUT)) {
            LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());
            SessionFailoverSystemTest.loseHost1AndBindHost2(fixture, pids, orderEntryPort);
            trading.reconnect(0, FIX_LOGON_TIMEOUT);
            LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());
            trading.stop(SETTLE);
            trading.assertUnharmed("chaos: the session's host lost, its sessions resumed on the spare");
        }
    }

    @Test
    @DisplayName("the coordinator crashes the flow goes on")
    void theCoordinatorCrashesTheFlowGoesOn() throws Exception {
        OrchestratorProcessFixture fixture = deployTopologyC();
        OrderFlow flow = flow("coordinator-crash");
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        LOG.info("Chaos: the coordinator crashes");
        fixture.killCoordinator();
        LockSupport.parkNanos(Duration.ofSeconds(8).toNanos());

        assertUnharmed(flow, 0, "the coordinator crashed");
    }

    /// T-0266: a market-data process of the scaled-out layer crashes (`kill -9`). The coordinator
    /// gives its slot to the spare; the slot's participant connects again through its slot's port,
    /// without resetting its sequence numbers, and its session goes on: its subscription resumes
    /// (not sent again), with the book as it was. The order flow is unharmed.
    @Test
    @DisplayName("a market data process crashes the spare takes its slot and its sessions resume")
    void aMarketDataProcessCrashesTheSpareTakesItsSlotAndItsSessionsResume() throws Exception {
        MediaDriver driver = OrchestratedVenue.launchDriver("chaos-md");
        drivers.add(driver);
        int processBasePort = MarketDataLayerSystemTest.freeBlock(110);
        int slotBasePort = MarketDataLayerSystemTest.freeBlock(4);
        orderEntryPort = SharedPortAllocator.allocate();
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, MarketDataLayerSystemTest.overlay(orderEntryPort, driver.aeronDirectoryName(),
            "aeron:udp?endpoint=127.0.0.1:" + SharedPortAllocator.allocate(),
            "aeron:udp?endpoint=127.0.0.1:" + SharedPortAllocator.allocate()));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c-market-data-layer.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .token("actives", "3")
            .token("processBasePort", Integer.toString(processBasePort))
            .token("slotBasePort", Integer.toString(slotBasePort))
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate())
            .agentHost("host-2", SharedPortAllocator.allocate())
            .agentHost("host-3", SharedPortAllocator.allocate())
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
        orchestrator = fixture;
        processes = MARKET_DATA_LAYER;
        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        awaitSlotsBound(fixture, 3);
        pids = OrchestratedVenue.pids(fixture, processes);
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_LOGON_TIMEOUT);
        clientDriverForFlow = driver;
        try (SlotForwarder forwarder = new SlotForwarder("127.0.0.1", slotBasePort, 3, slot -> {
                Integer process = MarketDataLayerSystemTest.holders(fixture).get(slot);
                return process == null || process < 0 ? -1 : processBasePort + process;
            });
             ResumingMarketDataClient md0 = new ResumingMarketDataClient("MD0", "TESTMARKET")) {
            assertThat(md0.connect("127.0.0.1", slotBasePort, true, FIX_LOGON_TIMEOUT)).isTrue();
            md0.subscribe("AAPL");
            assertThat(md0.awaitSnapshot("AAPL", FIX_LOGON_TIMEOUT)).as("MD0's first snapshot").isNotNull();
            OrderFlow flow = flow("market-data-crash");
            LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

            int holder = MarketDataLayerSystemTest.holders(fixture).get(0);
            String process = "host-" + (holder % 3 + 1) + ":market-data-" + holder;
            LOG.info("Chaos: market-data process {} ({}), holder of slot 0, crashes", holder, process);
            md0.clearSnapshots();
            OrchestratedVenue.kill(pid(process));
            long deadline = System.nanoTime() + FIX_LOGON_TIMEOUT.toNanos();
            while (System.nanoTime() < deadline) {
                Integer now = MarketDataLayerSystemTest.holders(fixture).get(0);
                if (!md0.connected() && now != null && now >= 0 && now != holder
                        && md0.connect("127.0.0.1", slotBasePort, false, Duration.ofSeconds(5))) {
                    break;
                }
                LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            }
            assertThat(MarketDataLayerSystemTest.holders(fixture).get(0)).as("slot 0's holder").isNotEqualTo(holder);
            assertThat(md0.awaitSnapshot("AAPL", FIX_LOGON_TIMEOUT)).as("MD0's subscription resumed").isNotNull();
            assertThat(md0.sequenceErrors()).as("MD0's session reset").isZero();

            assertUnharmed(flow, 0, "a market-data process crashed");
        }
    }

    private static void awaitSlotsBound(final OrchestratorProcessFixture fixture, final int slots) {
        long deadline = System.nanoTime() + DEPLOY_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            Map<Integer, Integer> holders = MarketDataLayerSystemTest.holders(fixture);
            if (holders.size() == slots && holders.values().stream().allMatch(p -> p >= 0)) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
        throw new IllegalStateException("the market-data slots not bound within " + DEPLOY_TIMEOUT);
    }

    // ---- harness ----

    private OrchestratorProcessFixture deployTopologyC() throws Exception {
        MediaDriver driver = OrchestratedVenue.launchDriver("chaos");
        drivers.add(driver);
        processes = TOPOLOGY_C;
        return deploy("topology-c.yaml", driver.aeronDirectoryName(), Map.of(), Map.of(), Map.of(), driver);
    }

    private OrchestratorProcessFixture deployTopologyD() throws Exception {
        for (int i = 1; i <= 3; i++) {
            drivers.add(OrchestratedVenue.launchDriver("chaos-d-host-" + i));
        }
        processes = TOPOLOGY_D;
        return deploy("topology-d.yaml", null, OrchestratedVenue.onDriver(drivers.get(0)),
            OrchestratedVenue.onDriver(drivers.get(1)), OrchestratedVenue.onDriver(drivers.get(2)), drivers.get(0));
    }

    private OrchestratorProcessFixture deploy(final String manifest, final @Nullable String aeronDirectory,
            final Map<String, String> host1, final Map<String, String> host2, final Map<String, String> host3,
            final MediaDriver clientDriver) throws Exception {
        orderEntryPort = SharedPortAllocator.allocate();
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(),
            aeronDirectory));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", manifest))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate(), host1)
            .agentHost("host-2", SharedPortAllocator.allocate(), host2)
            .agentHost("host-3", SharedPortAllocator.allocate(), host3)
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
        orchestrator = fixture;
        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        pids = OrchestratedVenue.pids(fixture, processes);
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_LOGON_TIMEOUT);
        clientDriverForFlow = clientDriver;
        return fixture;
    }

    private OrderFlow flow(final String name) {
        MediaDriver driver = clientDriverForFlow;
        if (driver == null) {
            throw new IllegalStateException("no venue deployed");
        }
        return new OrderFlow(client("TESTOE1", driver), client("TESTOE2", driver), "AAPL", FLOW_INTERVAL, name);
    }

    private ArtioFixTestClient client(final String compId, final MediaDriver driver) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, compId, "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        clients.add(client);
        client.libraryStreamIds(13, 14); // the session engine's library streams
        client.start();
        client.awaitLogon(FIX_LOGON_TIMEOUT);
        return client;
    }

    /// The flow's orders from `from` on: none lost, rejected, duplicated or out of order.
    private void assertUnharmed(final OrderFlow flow, final int from, final String scenario) throws Exception {
        flow.stop(SETTLE);
        OrderFlow.Outcome outcome = flow.outcome(from, List.copyOf(clients));
        LOG.info("Chaos ({}): {}", scenario, outcome);
        assertThat(outcome.orders()).as("orders sent").isPositive();
        assertThat(outcome.lost()).as(scenario + ": orders lost").isEmpty();
        assertThat(outcome.rejected()).as(scenario + ": orders rejected").isEmpty();
        assertThat(outcome.duplicated()).as(scenario + ": fills reported twice").isEmpty();
        assertThat(outcome.outOfOrder()).as(scenario + ": orders whose reports came out of order").isEmpty();
        assertThat(outcome.trades()).as(scenario + ": trades").isPositive();
    }

    private String leaderHost() {
        return "host-" + (OrchestratedVenue.awaitClusterLeader(workDir.resolve("transport"), DEPLOY_TIMEOUT) + 1);
    }

    private void awaitRole(final String host, final String role, final Duration timeout) {
        Path file = workDir.resolve("transport").resolve("cluster")
            .resolve("member-" + (Integer.parseInt(host.substring("host-".length())) - 1)).resolve("role");
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (Files.exists(file) && role.equals(Files.readString(file).trim())) {
                    return;
                }
            } catch (final IOException e) {
                // Being replaced: read it again.
            }
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
        throw new IllegalStateException("the member on " + host + " is not " + role + " within " + timeout);
    }

    private long pid(final String process) {
        Long pid = pids.get(process);
        if (pid == null) {
            throw new IllegalStateException("no pid for " + process + " in " + pids);
        }
        return pid;
    }

    private static void signal(final String signal, final long pid) throws IOException, InterruptedException {
        Process kill = new ProcessBuilder("kill", "-" + signal, Long.toString(pid)).inheritIO().start();
        assertThat(kill.waitFor()).as("kill -" + signal + " " + pid).isZero();
    }
}
