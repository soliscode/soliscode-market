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
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0092 — a Topology C venue deployed by the orchestrator takes a FIX order end to end: three
/// hosts, its matching layer an Aeron Cluster with a member on each (ADR 041).
///
/// Three hosts are simulated on this machine: each has its own orchestrator agent (its own port)
/// and its own roles, and every channel between the venue's processes is an Aeron UDP channel
/// on the host's address and the role's port block (`ManifestHostResolver`). The deploy goes the
/// production way: the manifest is applied to the coordinator's REST API and advanced step by
/// step (the members first); the coordinator asks each host's agent to start each role with the
/// command it resolved.
///
/// ```
///   host-1: session-active, admin-active, matching-member 0, market-data-primary
///   host-2: matching-member 1, market-data-standby
///   host-3: matching-member 2
///
///   FIX client ──► session-active ══ commands (cluster ingress, to the leader) ══► leader ══ log ══► members
///                        ▲  ◄═══════════ events (the leader's output stream) ═══════════╝
///   admin-active ══ admin broadcast (Aeron, to every reader) ══► session-active, market data, ...
///   (MARKET_STATE_OPEN at start)
/// ```
///
/// All the processes use this test's media driver (one machine), as the processes of one host
/// would use their host's; the channels between them are UDP all the same.
@Tag("system")
class TopologyCSystemTest {

    /// Venue roles of the manifest, as `<host>:<role>`.
    static final List<String> VENUE_PROCESSES = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member", "host-1:market-data-primary",
        "host-2:matching-member", "host-2:market-data-standby", "host-3:matching-member",
        "host-3:aggregation-replica");

    private static final Logger LOG = LoggerFactory.getLogger(TopologyCSystemTest.class);

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration FIX_LOGON_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration EXEC_TIMEOUT = Duration.ofSeconds(15);

    private final Path workDir = Path.of("/tmp/topology-c-orchestrated");

    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private @Nullable ArtioFixTestClient fixClient;

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        mediaDriver = OrchestratedVenue.launchDriver("topology-c");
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
        MediaDriver driver = mediaDriver;
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("an orchestrator deployed topology c takes a fix order through its matching cluster")
    void anOrchestratorDeployedTopologyCTakesAFixOrderThroughItsMatchingCluster() throws Exception {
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
        // A completed deploy has every process running; the session process takes FIX logons
        // once its order-entry acceptor is listening.
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_LOGON_TIMEOUT);

        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, "TESTOE1", "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        fixClient = client;
        client.libraryStreamIds(13, 14);
        client.start();
        // The logon is taken once the admin process's MARKET_STATE_OPEN has reached the session
        // process over the Aeron admin broadcast.
        client.awaitLogon(FIX_LOGON_TIMEOUT);

        // FIX → session-active → cluster ingress → leader → log, committed → service → the leader's
        // output stream → session-active → FIX.
        assertThat(roundTrip(client)).isNew();
    }

    /// Sends a limit order and returns its first execution report. One resend is allowed for the
    /// documented per-logon window (T-0123), as in the Topology B multi-process test.
    static FixView roundTrip(final ArtioFixTestClient client) {
        RuntimeException lastTimeout = new IllegalStateException("no attempt made");
        for (int attempt = 1; attempt <= 2; attempt++) {
            String clOrdId = "ord-" + System.nanoTime();
            client.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2').quantity("100").price("100").build());
            try {
                return client.awaitExecReport(clOrdId, EXEC_TIMEOUT);
            } catch (final RuntimeException e) {
                lastTimeout = e;
                LOG.warn("Attempt {} lost its order (T-0123 logon window): {}", attempt, e.toString());
            }
        }
        throw lastTimeout;
    }

    private MediaDriver driver() {
        MediaDriver driver = mediaDriver;
        if (driver == null) {
            throw new IllegalStateException("no media driver");
        }
        return driver;
    }
}
