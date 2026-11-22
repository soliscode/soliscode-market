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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0269 (ADR 043) — the order-entry sessions survive the loss of the session's host (Topology D,
/// deployed by the orchestrator, three hosts simulated on this machine):
///
/// ```
///   host-1: session-active, admin-active, matching-member 0
///   host-2: session-cold-spare, matching-member 1
///   host-3: matching-member 2, market-data-primary, market-data-standby
/// ```
///
/// The cold spare follows the active's session journal. Mid-flow, host-1 is lost (its agent and
/// every process on it, `kill -9`); the operator binds the session to host-2, which takes the
/// sessions over and binds its acceptor. The two participants log on again **without** resetting
/// their sequence numbers, each having forgotten the last messages it received, and the flow goes
/// on: the numbers continue, the venue answers their resend requests with the messages it holds
/// (`PossDupFlag=Y`) and gap-fills the rest, the orders they sent while it was gone are taken from
/// their resends, and every `ExecutionReport` arrives, any repeat marked ([ResumingOrderFlow]).
/// Before the loss, the spare reports how far behind the active its copy is (its log's
/// `Session replication:` lines, the `session.replication.lag.*` metrics).
@Tag("system")
class SessionFailoverSystemTest {

    static final List<String> VENUE_PROCESSES = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member",
        "host-2:session-cold-spare", "host-2:matching-member",
        "host-3:matching-member", "host-3:market-data-primary", "host-3:market-data-standby");

    private static final Logger LOG = LoggerFactory.getLogger(SessionFailoverSystemTest.class);
    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration BIND_TIMEOUT = Duration.ofSeconds(90);
    private static final Pattern LAG = Pattern.compile(
        "Session replication: following the active's journal, (\\d+) records applied, (\\d+) participants, "
            + "lag (-?\\d+) bytes, (\\d+) ms");

    private final Path workDir = Path.of("/tmp/session-failover-orchestrated");
    private final List<MediaDriver> drivers = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;
    private @Nullable ResumingOrderFlow flow;
    private Map<String, Long> pids = Map.of();

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        for (final String host : List.of("host-1", "host-2", "host-3")) {
            drivers.add(OrchestratedVenue.launchDriver("session-failover-" + host));
        }
    }

    @AfterEach
    void teardown() {
        ResumingOrderFlow f = flow;
        if (f != null) {
            f.close();
        }
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            OrchestratedVenue.stopAll(fixture, VENUE_PROCESSES);
            fixture.close();
        }
        pids.values().forEach(OrchestratedVenue::kill);
        drivers.forEach(MediaDriver::close);
    }

    @Test
    @DisplayName("when the sessions host is lost the spare resumes the sessions and every report arrives")
    void whenTheSessionsHostIsLostTheSpareResumesTheSessionsAndEveryReportArrives() throws Exception {
        int orderEntryPort = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy(workDir, orderEntryPort, drivers);
        orchestrator = fixture;
        pids = OrchestratedVenue.pids(fixture, VENUE_PROCESSES);

        ResumingOrderFlow trading = new ResumingOrderFlow("localhost", orderEntryPort, "AAPL",
            Duration.ofMillis(25), BIND_TIMEOUT);
        flow = trading;
        LockSupport.parkNanos(Duration.ofSeconds(6).toNanos());

        // The spare's copy is current, and it says how far behind it is.
        long[] lag = awaitLagReport(workDir.resolve("agent-host-2.log"), Duration.ofSeconds(30));
        LOG.info("The spare's copy before the loss: {} records, {} participants, lag {} bytes, {} ms", lag[0], lag[1],
            lag[2], lag[3]);
        assertThat(lag[0]).as("journal records the spare applied").isPositive();
        assertThat(lag[1]).as("participants the spare knows").isEqualTo(2);
        assertThat(lag[3]).as("the spare's lag (ms)").isLessThan(5_000);

        loseHost1AndBindHost2(fixture, pids, orderEntryPort);
        trading.reconnect(3, BIND_TIMEOUT);
        LockSupport.parkNanos(Duration.ofSeconds(4).toNanos());
        trading.stop(Duration.ofSeconds(5));

        trading.assertUnharmed("the session's host lost, the spare took the sessions over");
        assertThat(trading.buyer().resendRequests() + trading.seller().resendRequests())
            .as("the participants asked for what they had not received").isPositive();
        assertThat(ResumingOrderFlow.marked(trading.buyer()) + ResumingOrderFlow.marked(trading.seller()))
            .as("reports resent (PossDupFlag=Y or PossResend=Y)").isPositive();
        assertThat(trading.buyer().venueResendRequests() + trading.seller().venueResendRequests())
            .as("the venue asked for the orders sent while it was gone").isPositive();
    }

    /// Deploys Topology D, its session replicated (the orchestrator configures it for both session
    /// roles).
    static OrchestratorProcessFixture deploy(final Path workDir, final int orderEntryPort,
            final List<MediaDriver> drivers) throws Exception {
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), null));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-d.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(0)))
            .agentHost("host-2", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(1)))
            .agentHost("host-3", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(2)))
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
        try {
            OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
            OrchestratedVenue.awaitListening(orderEntryPort, BIND_TIMEOUT);
        } catch (final Exception | AssertionError e) {
            fixture.close();
            throw e;
        }
        return fixture;
    }

    /// host-1 is lost: its agent and every process on it are killed (`kill -9`). The operator then
    /// binds the region's session to host-2, whose spare takes the sessions over and binds.
    static void loseHost1AndBindHost2(final OrchestratorProcessFixture fixture, final Map<String, Long> pids,
            final int orderEntryPort) {
        LOG.info("Losing host-1: its agent and its processes");
        fixture.killAgent("host-1");
        for (final Map.Entry<String, Long> process : pids.entrySet()) {
            if (process.getKey().startsWith("host-1:")) {
                OrchestratedVenue.kill(process.getValue());
            }
        }
        OrchestratedVenue.awaitNotListening(orderEntryPort, BIND_TIMEOUT);
        String bound = OrchestratedVenue.post(fixture.coordinatorBaseUrl() + "/coordinator/v1/session/bind",
            "{\"region\":\"us-east-test\",\"activeHostId\":\"host-2\",\"operator\":\"system-test\"}",
            fixture.bearerToken());
        assertThat(bound).contains("\"activeHostId\":\"host-2\"");
        OrchestratedVenue.awaitListening(orderEntryPort, BIND_TIMEOUT);
    }

    /// The spare's last report of its copy: records applied, participants, lag in bytes and in ms.
    static long[] awaitLagReport(final Path log, final Duration timeout) throws IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            if (Files.exists(log)) {
                Matcher matcher = LAG.matcher(Files.readString(log));
                long[] last = null;
                while (matcher.find()) {
                    last = new long[] {Long.parseLong(matcher.group(1)), Long.parseLong(matcher.group(2)),
                        Long.parseLong(matcher.group(3)), Long.parseLong(matcher.group(4))};
                }
                if (last != null && last[1] >= 2) {
                    return last;
                }
            }
            if (System.nanoTime() > deadline) {
                throw new AssertionError("the spare reported no copy of the active's sessions in " + log);
            }
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        }
    }
}
