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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 (Feature 036 §7, Topology D) — the region's session moves to the cold spare when its
/// host is lost, and the venue takes FIX orders there.
///
/// Three hosts are simulated on this machine, each with its own orchestrator agent and its own
/// media driver (as three hosts would have), deployed by the orchestrator:
///
/// ```
///   host-1: session-active, admin-active, matching-member 0
///   host-2: session-cold-spare, matching-member 1
///   host-3: matching-member 2, market-data-primary, market-data-standby
/// ```
///
/// The matching layer is an Aeron Cluster of three members, one per host (ADR 041). The cold spare
/// starts in full (`market.session.mode=COLD_SPARE`): it reads the admin broadcast and the cluster's
/// output stream, but its FIX acceptor is not bound. The session on host-1 is
/// stopped (its host lost); the operator binds the region's session to host-2 through the
/// coordinator (`POST /coordinator/v1/session/bind`), which writes the active binding in etcd; the
/// cold spare, watching it, binds its acceptor. A client reconnects (FIX sequence numbers start
/// afresh, ADR-024) and its order goes host-2 → the cluster's ingress → the leader → its output
/// stream → host-2. The cold spare is the session's producer again, in a newer epoch.
@Tag("system")
class TopologyDSystemTest {

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration BIND_TIMEOUT = Duration.ofSeconds(90);

    private static final List<String> VENUE_PROCESSES = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member",
        "host-2:session-cold-spare", "host-2:matching-member", "host-2:aggregation-replica",
        "host-3:matching-member", "host-3:market-data-primary", "host-3:market-data-standby",
        "host-3:aggregation-replica");

    private final Path workDir = Path.of("/tmp/topology-d-orchestrated");
    private final List<MediaDriver> drivers = new ArrayList<>();
    private final List<ArtioFixTestClient> clients = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        for (final String host : List.of("host-1", "host-2", "host-3")) {
            drivers.add(OrchestratedVenue.launchDriver("topology-d-" + host));
        }
    }

    @AfterEach
    void teardown() {
        for (final ArtioFixTestClient client : clients) {
            try { client.stop(); } catch (final RuntimeException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            OrchestratedVenue.stopAll(fixture, VENUE_PROCESSES);
            fixture.close();
        }
        drivers.forEach(MediaDriver::close);
    }

    @Test
    @DisplayName("when the sessions host is lost the cold spare is bound and takes orders")
    void whenTheSessionsHostIsLostTheColdSpareIsBoundAndTakesOrders() throws Exception {
        int orderEntryPort = SharedPortAllocator.allocate();
        Path overlay = workDir.resolve("overlay.yml");
        // Each host's processes are put on its own media driver by their agent (`onDriver`).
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
        orchestrator = fixture;

        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        OrchestratedVenue.awaitListening(orderEntryPort, BIND_TIMEOUT);

        // The active session, on host-1, trades.
        ArtioFixTestClient onHost1 = client(orderEntryPort, drivers.get(0));
        assertThat(TopologyCSystemTest.roundTrip(onHost1)).isNew();

        // host-1's session is lost. Nothing else takes FIX logons: the cold spare is unbound.
        OrchestratedVenue.stopProcess(fixture, "host-1", "session-active");
        OrchestratedVenue.awaitNotListening(orderEntryPort, BIND_TIMEOUT);
        onHost1.stop();
        clients.remove(onHost1);

        // The operator binds the region's session to host-2.
        String bound = OrchestratedVenue.post(fixture.coordinatorBaseUrl() + "/coordinator/v1/session/bind",
            "{\"region\":\"us-east-test\",\"activeHostId\":\"host-2\",\"operator\":\"system-test\"}",
            fixture.bearerToken());
        assertThat(bound).contains("\"activeHostId\":\"host-2\"");

        // The cold spare binds its acceptor, and a client that reconnects trades through it.
        OrchestratedVenue.awaitListening(orderEntryPort, BIND_TIMEOUT);
        ArtioFixTestClient onHost2 = client(orderEntryPort, drivers.get(1));
        assertThat(TopologyCSystemTest.roundTrip(onHost2)).isNew();
    }

    private ArtioFixTestClient client(final int orderEntryPort, final MediaDriver hostDriver) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, "TESTOE1", "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, hostDriver.aeronDirectoryName());
        clients.add(client);
        client.libraryStreamIds(13, 14);
        client.start();
        client.awaitLogon(BIND_TIMEOUT);
        return client;
    }
}
