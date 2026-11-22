/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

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
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 — the matching engine's unplanned-failover recovery time (RTO), in a Topology C venue
/// deployed by the orchestrator, against the dev SLO of `performance-targets.md` §6 ("Unplanned-
/// failover RTO (matching)": < 15 s production, < 30 s dev; §4.9).
///
/// The matching layer is an Aeron Cluster of three members, one per host (ADR 041). The leader
/// is killed outright (`kill -9`), with its host's agent (so that nothing restarts it: its host is
/// lost). The two followers elect a new leader once the old one's heartbeats stop
/// (`market.cluster.leader-heartbeat-timeout-ms`, 2 s in the overlay); the session process's
/// cluster client follows it and resends what was not acknowledged. RTO is the wall-clock time
/// from the kill to the first new order acknowledged: an order is sent every half-second until one
/// is.
@Tag("system")
class FailoverRtoSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(FailoverRtoSystemTest.class);

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration FIX_LOGON_TIMEOUT = Duration.ofSeconds(90);
    /// `performance-targets.md` §6, dev SLO.
    private static final Duration RTO_SLO = Duration.ofSeconds(30);
    private static final Duration PROBE_TIMEOUT = Duration.ofMillis(500);

    private static final List<String> VENUE_PROCESSES = TopologyCSystemTest.VENUE_PROCESSES;

    private final Path workDir = Path.of("/tmp/failover-rto-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private @Nullable ArtioFixTestClient fixClient;
    private Map<String, Long> pids = Map.of();

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        mediaDriver = OrchestratedVenue.launchDriver("failover-rto");
    }

    @AfterEach
    void teardown() {
        ArtioFixTestClient client = fixClient;
        if (client != null) {
            try { client.stop(); } catch (final RuntimeException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            OrchestratedVenue.stopAll(fixture, VENUE_PROCESSES);
            fixture.close();
        }
        // The lost host's agent is gone: its processes are killed here.
        pids.values().forEach(OrchestratedVenue::kill);
        MediaDriver driver = mediaDriver;
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("when the cluster leader is lost a new leader acknowledges orders within the rto slo")
    void whenTheClusterLeaderIsLostANewLeaderAcknowledgesOrdersWithinTheRtoSlo() throws Exception {
        MediaDriver driver = driver();
        int orderEntryPort = SharedPortAllocator.allocate();
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(),
            driver.aeronDirectoryName()));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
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
        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        pids = OrchestratedVenue.pids(fixture, VENUE_PROCESSES);
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_LOGON_TIMEOUT);

        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, "TESTOE1", "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        fixClient = client;
        client.libraryStreamIds(13, 14);
        client.start();
        client.awaitLogon(FIX_LOGON_TIMEOUT);
        assertThat(TopologyCSystemTest.roundTrip(client).getChar(FixTags.EXEC_TYPE))
            .as("the cluster acknowledges").isEqualTo('0');

        // The leader's host is lost: its agent and the leader, at once.
        int leader = OrchestratedVenue.awaitClusterLeader(workDir.resolve("transport"), FIX_LOGON_TIMEOUT);
        String leaderHost = "host-" + (leader + 1);
        Long leaderPid = pids.get(leaderHost + ":matching-member");
        assertThat(leaderPid).as("the leader's pid").isNotNull();
        LOG.info("Killing the cluster leader, member {} on {} (pid {})", leader, leaderHost, leaderPid);
        fixture.killAgent(leaderHost);
        long killedAt = System.nanoTime();
        OrchestratedVenue.kill(leaderPid);

        Duration rto = null;
        int probes = 0;
        while (rto == null && System.nanoTime() - killedAt < 2 * RTO_SLO.toNanos()) {
            probes++;
            String clOrdId = "rto-" + probes + "-" + System.nanoTime();
            client.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2').quantity("1").price("100").build());
            try {
                FixView ack = client.awaitExecReport(clOrdId, PROBE_TIMEOUT);
                rto = Duration.ofNanos(System.nanoTime() - killedAt);
                assertThat(ack.getChar(FixTags.EXEC_TYPE)).as("the new leader acknowledges, not rejects")
                    .isEqualTo('0');
            } catch (final RuntimeException notYet) {
                // No acknowledgement yet: no new leader yet.
            }
        }
        LOG.info("Matching failover RTO: {} ({} probes); dev SLO {}", rto, probes, RTO_SLO);
        assertThat(rto).as("an order was acknowledged after the primary was lost").isNotNull();
        assertThat(rto).as("matching failover RTO").isLessThan(RTO_SLO);
    }

    private MediaDriver driver() {
        MediaDriver driver = mediaDriver;
        if (driver == null) {
            throw new IllegalStateException("no media driver");
        }
        return driver;
    }
}
