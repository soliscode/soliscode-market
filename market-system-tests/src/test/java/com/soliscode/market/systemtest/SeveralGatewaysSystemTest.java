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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0522 (ADR 057) — several gateways, deployed by the orchestrator, each host its own agent and
/// media driver, simulated on this machine.
///
/// **Two gateways serve one firm** ([#twoGatewaysServeOneFirm], Topology C): `TESTOE1` is assigned to
/// gateway 1 (host-1) and `TESTOE2` to gateway 2 (host-2).
///
/// - Each session logs on to its own gateway; a Logon to the other is refused with a Logout that names
///   the right one.
/// - The two sessions trade with each other, and each gets its own reports from its own gateway.
/// - Under a burst from both at once, each session's own rules are exact on its gateway: of twenty
///   resting orders, exactly as many as its open-exposure limit holds are accepted, and a `ClOrdID`
///   sent twice is accepted once.
/// - Gateway 2 is killed and started again by its agent; its session logs on again and trades.
/// - Every order id that reached the logs (in every acknowledgement and fill) is distinct, and its top
///   16 bits are the producer, the gateway that took it.
///
/// **An old active waits as a spare** ([#anOldActiveStartedAgainAfterATakeoverWaitsAsASpare], Topology
/// D): the operator binds the gateway to host-2 while host-1 is up. The spare reads back, which fences
/// host-1; host-1 exits with status 71, which its agent does not count as a crash, and starts it again.
/// Started again, it reads that the binding names host-2, and waits: it does not take the gateway
/// back, its port stays closed, and host-2 goes on serving.
@Tag("system")
class SeveralGatewaysSystemTest {

    static final List<String> TWO_GATEWAYS = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member", "host-1:market-data-primary",
        "host-2:session-active", "host-2:matching-member", "host-2:market-data-standby",
        "host-2:aggregation-replica", "host-3:matching-member", "host-3:aggregation-replica");

    private static final Logger LOG = LoggerFactory.getLogger(SeveralGatewaysSystemTest.class);
    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration BIND_TIMEOUT = Duration.ofSeconds(120);
    private static final String VENUE = "TESTMARKET";
    private static final String ONE = "TESTOE1";
    private static final String TWO = "TESTOE2";
    /// Each session's open-exposure limit holds five resting orders of 10 at 50 ($500 each, NV-1).
    private static final int HELD = 5;
    /// Each session's throttle: a bucket of this many orders, refilled by one a second.
    private static final int BUCKET = 12;

    private final Path workDir = Path.of("/tmp/several-gateways-orchestrated");
    private final List<MediaDriver> drivers = new ArrayList<>();
    private final List<RawFixClient> clients = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;
    private List<String> processes = List.of();
    private Map<String, Long> pids = Map.of();

    @AfterEach
    void teardown() {
        for (final RawFixClient client : clients) {
            try { client.close(); } catch (final IOException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        List<Long> running = new ArrayList<>(pids.values());
        try {
            if (fixture != null) {
                for (final String process : processes) {
                    try {
                        running.addAll(OrchestratedVenue.pids(fixture, List.of(process)).values());
                    } catch (final RuntimeException e) {
                        LOG.info("{}'s process id was not read at the teardown", process);
                    }
                }
                OrchestratedVenue.stopAll(fixture, processes);
                fixture.close();
            }
        } finally {
            running.forEach(OrchestratedVenue::kill);
            String mark = workDir.toString();
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline) {
                List<ProcessHandle> left = ProcessHandle.allProcesses()
                    .filter(p -> p.pid() != ProcessHandle.current().pid() && p.isAlive()
                        && p.info().commandLine().map(line -> line.contains(mark)).orElse(false))
                    .toList();
                if (left.isEmpty()) {
                    break;
                }
                left.forEach(ProcessHandle::destroyForcibly);
                LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            }
        }
        drivers.forEach(MediaDriver::close);
        drivers.clear();
        clients.clear();
        orchestrator = null;
        pids = Map.of();
    }

    @Test
    @DisplayName("two gateways serve one firm, each session's rules are exact under load, and order ids never repeat")
    void twoGatewaysServeOneFirm() throws Exception {
        int portOne = SharedPortAllocator.allocate();
        int portTwo = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy("topology-c-two-gateways.yaml", "gatewayTwoPort", portOne,
            portTwo, TWO_GATEWAYS);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);

        assertALogonToTheOtherGatewayIsRefused(TWO, portOne, 2);
        assertALogonToTheOtherGatewayIsRefused(ONE, portTwo, 1);
        RawFixClient one = logOn(ONE, portOne);
        RawFixClient two = logOn(TWO, portTwo);

        // A trade between the two gateways' sessions: each gets its own fill from its own gateway.
        newOrder(one, "S1", '2', 10, "60");
        one.report("S1", '0');
        newOrder(two, "B1", '1', 10, "60");
        two.report("B1", 'F');
        one.report("S1", 'F');

        // A burst from both at once: each session's open exposure and ClOrdIDs are its gateway's, exactly.
        long burstStarted = System.nanoTime();
        newOrder(two, "R2-0", '1', 10, "50");
        newOrder(two, "R2-0", '1', 10, "49"); // the ClOrdID again, at once
        for (int i = 0; i < 20; i++) {
            newOrder(one, "R1-" + i, '1', 10, "50");
            if (i > 0) {
                newOrder(two, "R2-" + i, '1', 10, "50");
            }
        }
        one.settle();
        two.settle();
        long refills = (System.nanoTime() - burstStarted + 999_999_999L) / 1_000_000_000L;
        // Each session's throttle is its own gateway's: of its burst, at most its bucket and the refills
        // since pass, and every other one is refused for the rate, exactly.
        for (final RawFixClient client : List.of(one, two)) {
            String prefix = client == one ? "R1-" : "R2-";
            long sent = 20 + (client == one ? 0 : 1);
            long throttled = refusedFor(client, prefix, "rate");
            // Its one earlier order (S1 or B1) may not have been refilled by the burst's start.
            assertThat(throttled).as("%s's orders refused for the rate", prefix)
                .isBetween(sent - BUCKET - refills, sent - BUCKET + 1);
            assertThat(accepted(client, prefix) + refusedFor(client, prefix, "")).as("every order answered once")
                .isEqualTo(sent);
        }
        assertThat(accepted(one, "R1-")).as("%s's resting orders within its exposure limit", ONE).isEqualTo(HELD);
        assertThat(accepted(two, "R2-")).as("%s's resting orders within its exposure limit", TWO).isEqualTo(HELD);
        assertThat(acceptedExactly(two, "R2-0")).as("R2-0 is accepted once").isEqualTo(1);
        assertThat(refused(two, "R2-0")).as("and its second sending refused").isEqualTo(1);
        // Room for the trade after the restart: each session cancels one resting order.
        one.send("F", "41=R1-0|11=R1-0-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        one.report("R1-0-C", '4');
        two.send("F", "41=R2-0|11=R2-0-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        two.report("R2-0-C", '4');

        // Gateway 2 is killed and started again by its agent: its session logs on again and trades.
        Long old = OrchestratedVenue.pids(fixture, List.of("host-2:session-active")).get("host-2:session-active");
        assertThat(old).isNotNull();
        OrchestratedVenue.kill(old);
        OrchestratedVenue.awaitNotListening(portTwo, BIND_TIMEOUT);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);
        clients.remove(two);
        two.close();
        RawFixClient again = logOn(TWO, portTwo);
        newOrder(one, "S2", '2', 1, "60"); // within the room left
        one.report("S2", '0');
        newOrder(again, "B2", '1', 1, "60");
        again.report("B2", 'F');
        one.report("S2", 'F');

        Set<String> orderIds = new HashSet<>();
        List<String> all = new ArrayList<>();
        for (final RawFixClient client : List.of(one, two, again)) {
            client.received().stream().filter(m -> RawFixClient.type(m).equals("8"))
                .filter(m -> !RawFixClient.value(m, 97).equals("Y"))
                .filter(m -> "0F".indexOf(RawFixClient.value(m, 150).charAt(0)) >= 0)
                .forEach(m -> {
                    String id = RawFixClient.value(m, 37) + "/" + RawFixClient.value(m, 11);
                    all.add(id);
                    orderIds.add(id);
                    long orderId = Long.parseLong(RawFixClient.value(m, 37));
                    long producer = orderId >>> 48;
                    assertThat(producer).as("the producer of %s, the gateway of %s", m, RawFixClient.value(m, 49))
                        .isEqualTo(client == one ? 1L : 2L);
                });
        }
        Map<String, List<String>> byOrderId = new java.util.TreeMap<>();
        for (final String id : orderIds) {
            byOrderId.computeIfAbsent(id.substring(0, id.indexOf('/')), k -> new ArrayList<>()).add(id);
        }
        assertThat(byOrderId.values()).as("no two orders have one id, across both gateways and a restart")
            .allMatch(ids -> ids.size() == 1);
        assertThat(byOrderId).as("the orders seen").hasSizeGreaterThanOrEqualTo(2 * HELD + 4);
        LOG.info("Order ids seen: {} reports, {} orders", all.size(), byOrderId.size());
    }

    @Test
    @DisplayName("an old active started again after a takeover waits as a spare and does not take the gateway back")
    void anOldActiveStartedAgainAfterATakeoverWaitsAsASpare() throws Exception {
        int port = SharedPortAllocator.allocate();
        int sparePort = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy("topology-d-spare-port.yaml", "spareOrderEntryPort", port,
            sparePort, GatewayReadBackSystemTest.VENUE_PROCESSES);
        Long first = OrchestratedVenue.pids(fixture, List.of("host-1:session-active")).get("host-1:session-active");
        RawFixClient one = logOn(ONE, port);
        newOrder(one, "O1", '1', 10, "50");
        String firstAck = one.report("O1", '0');

        // The operator binds the gateway to host-2 while host-1 is up.
        String bound = OrchestratedVenue.post(fixture.coordinatorBaseUrl() + "/coordinator/v1/session/bind",
            "{\"region\":\"us-east-test\",\"activeHostId\":\"host-2\",\"operator\":\"system-test\"}",
            fixture.bearerToken());
        assertThat(bound).contains("\"activeHostId\":\"host-2\"");
        OrchestratedVenue.awaitListening(sparePort, BIND_TIMEOUT);
        OrchestratedVenue.awaitNotListening(port, BIND_TIMEOUT);

        // host-1 was fenced: status 71, not counted; its agent starts it again, and it waits.
        Path agentLog = workDir.resolve("agent-host-1.log");
        awaitLine(agentLog, "exited fenced (status 71); restarting, not counted towards the circuit breaker");
        long deadline = System.nanoTime() + BIND_TIMEOUT.toNanos();
        Long restarted = first;
        while (System.nanoTime() < deadline && (restarted == null || restarted.equals(first))) {
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
            restarted = OrchestratedVenue.pids(fixture, List.of("host-1:session-active")).get("host-1:session-active");
        }
        assertThat(restarted).as("host-1's session process, started again").isNotNull().isNotEqualTo(first);
        awaitLine(agentLog, "active binding names host-2; staying unbound");
        LockSupport.parkNanos(Duration.ofSeconds(10).toNanos());
        assertThat(OrchestratedVenue.listening(port)).as("the old active does not take the gateway back").isFalse();
        assertThat(Files.readString(agentLog)).as("its agent's breaker").doesNotContain("Circuit OPEN for role");

        // host-2 is not fenced: its session serves the order and a new one.
        RawFixClient moved = logOn(ONE, sparePort);
        moved.send("F", "41=O1|11=O1-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        moved.report("O1-C", '4');
        newOrder(moved, "O2", '1', 10, "50");
        String secondAck = moved.report("O2", '0');
        long before = Long.parseLong(RawFixClient.value(firstAck, 37));
        long after = Long.parseLong(RawFixClient.value(secondAck, 37));
        assertThat(after).as("an order id after the takeover is not one from before it").isNotEqualTo(before);
        assertThat(List.of(before >>> 48, after >>> 48)).as("both are gateway 1's, its producer").containsOnly(1L);
    }

    private OrchestratorProcessFixture deploy(final String manifest, final String portToken, final int port,
            final int otherPort, final List<String> venueProcesses) throws IOException, InterruptedException {
        OrchestratedVenue.cleanWorkDir(workDir);
        for (final String host : List.of("host-1", "host-2", "host-3")) {
            drivers.add(OrchestratedVenue.launchDriver("several-gateways-" + host));
        }
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, settings(port, manifest.contains("two-gateways")));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", manifest))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .token(portToken, String.valueOf(otherPort))
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(0)))
            .agentHost("host-2", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(1)))
            .agentHost("host-3", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(2)))
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
        orchestrator = fixture;
        processes = venueProcesses;
        try {
            OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
            OrchestratedVenue.awaitListening(port, BIND_TIMEOUT);
        } catch (final Exception | AssertionError e) {
            for (final String host : List.of("host-1", "host-2", "host-3")) {
                Path log = workDir.resolve("agent-" + host + ".log");
                if (Files.exists(log)) {
                    LOG.error("The deploy failed; {}'s warnings and errors:\n{}", host, String.join("\n",
                        Files.readAllLines(log).stream().filter(line -> line.contains(" WARN ")
                            || line.contains(" ERROR ") || line.contains("Caused by")).limit(25)
                            .map(line -> line.length() > 300 ? line.substring(0, 300) : line).toList()));
                }
            }
            throw e;
        }
        pids = OrchestratedVenue.pids(fixture, venueProcesses);
        return fixture;
    }

    /// The orchestrated venue's settings: with two gateways `TESTOE2` is gateway 2's; each session's open
    /// exposure holds [#HELD] resting orders of 10 at 50.
    private static String settings(final int orderEntryPort, final boolean twoGateways) {
        String settings = OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), null);
        assertThat(settings).contains("    max-open-exposure: 10000000000000")
            .contains("        - target-comp-id: TESTOE2\n");
        assertThat(settings).contains("  rate-limit: { enabled: false }");
        String limited = settings.replace("    max-open-exposure: 10000000000000",
                "    max-open-exposure: " + (HELD * 10 * 50 * 10_000L));
        limited = limited.replace("  rate-limit: { enabled: false }",
            "  rate-limit: { enabled: true, session: { capacity: " + BUCKET + ", refill-per-second: 1 } }");
        return !twoGateways ? limited : limited.replace("        - target-comp-id: TESTOE2\n",
                "        - target-comp-id: TESTOE2\n          gateway: 2\n");
    }

    private void assertALogonToTheOtherGatewayIsRefused(final String compId, final int port, final int gateway)
            throws IOException {
        RawFixClient wrong = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        try {
            wrong.send("A", "98=0|108=30|141=Y|");
            String reply = wrong.await(m -> RawFixClient.type(m).equals("A") || RawFixClient.type(m).equals("5"),
                "the answer to a Logon on the other gateway");
            assertThat(RawFixClient.type(reply)).as("refused: %s", reply).isEqualTo("5");
            assertThat(RawFixClient.value(reply, 58)).contains("is served by gateway " + gateway);
        } finally {
            wrong.close();
        }
    }

    private RawFixClient logOn(final String compId, final int port) throws IOException {
        RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        clients.add(client);
        client.logon("141=Y|");
        return client;
    }

    private static void newOrder(final RawFixClient client, final String clOrdId, final char side,
            final int quantity, final String price) throws IOException {
        client.send("D", "11=" + clOrdId + "|55=AAPL|54=" + side + "|60=" + RawFixClient.now() + "|38=" + quantity
            + "|40=2|44=" + price + "|59=0|");
    }

    /// The new orders acknowledged whose `ClOrdID` starts with `prefix`.
    private static long accepted(final RawFixClient client, final String prefix) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("0") && RawFixClient.value(m, 11).startsWith(prefix)).count();
    }

    /// The new orders acknowledged with this exact `ClOrdID`.
    private static long acceptedExactly(final RawFixClient client, final String clOrdId) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("0") && RawFixClient.value(m, 11).equals(clOrdId)).count();
    }

    /// The new orders refused whose `ClOrdID` starts with `prefix` and whose text has `text` (any case).
    private static long refusedFor(final RawFixClient client, final String prefix, final String text) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("8") && RawFixClient.value(m, 11).startsWith(prefix)
            && RawFixClient.value(m, 58).toLowerCase(java.util.Locale.ROOT).contains(text)).count();
    }

    /// The new orders refused with this exact `ClOrdID`.
    private static long refused(final RawFixClient client, final String clOrdId) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("8") && RawFixClient.value(m, 11).equals(clOrdId)).count();
    }

    private static void awaitLine(final Path log, final String line) throws IOException {
        long deadline = System.nanoTime() + BIND_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(log) && Files.readString(log).contains(line)) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        }
        throw new AssertionError("no line \"" + line + "\" in " + log + " within " + BIND_TIMEOUT);
    }
}
