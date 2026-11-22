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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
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
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 — a rolling deploy of the matching layer, under a steady flow of orders, rejects none
/// and loses none.
///
/// A Topology C venue is deployed by the orchestrator, its matching layer an Aeron Cluster of three
/// members (ADR 041). While a client sends a limit order every 50 ms, a buy and a sell at the same
/// price in turn (T-0266: so that they trade, and the session's limit of 1,000 resting orders is not
/// reached however long the deploy takes; a flow of buys only refused its 1,001st), the manifest is
/// applied again
/// for the members only: the coordinator stops, restarts and waits for each member in turn, and
/// moves to the next only once the restarted one has rejoined the cluster and caught up (its
/// readiness). The cluster keeps its majority throughout; when the leader is the one restarted, the
/// others elect a new one and the session's cluster client resends what was not acknowledged. The
/// test counts, from the FIX messages the client received, the orders acknowledged and the orders
/// rejected, and requires every order acknowledged and none rejected.
@Tag("system")
class RollingDeploySystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(RollingDeploySystemTest.class);

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration FIX_LOGON_TIMEOUT = Duration.ofSeconds(90);
    private static final long ORDER_INTERVAL_NANOS = Duration.ofMillis(50).toNanos();

    private static final List<String> VENUE_PROCESSES = TopologyCSystemTest.VENUE_PROCESSES;

    private final Path workDir = Path.of("/tmp/rolling-deploy-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private @Nullable ArtioFixTestClient fixClient;

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        mediaDriver = OrchestratedVenue.launchDriver("rolling-deploy");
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
    @DisplayName("a rolling deploy of the matching cluster under steady order flow rejects and loses no order")
    void aRollingDeployOfTheMatchingClusterUnderSteadyOrderFlowRejectsAndLosesNoOrder() throws Exception {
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
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_LOGON_TIMEOUT);
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, "TESTOE1", "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        fixClient = client;
        client.libraryStreamIds(13, 14);
        client.start();
        client.awaitLogon(FIX_LOGON_TIMEOUT);
        assertThat(TopologyCSystemTest.roundTrip(client).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // The order flow, on its own thread, through the deploy.
        List<String> sent = new ArrayList<>();
        AtomicBoolean flowing = new AtomicBoolean(true);
        Thread flow = new Thread(() -> {
            long next = System.nanoTime();
            int n = 0;
            while (flowing.get()) {
                String clOrdId = "roll-" + (++n);
                client.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(clOrdId).symbol("AAPL").side(n % 2 == 1 ? '1' : '2').orderType('2').quantity("1")
                    .price("100").build());
                synchronized (sent) {
                    sent.add(clOrdId);
                }
                next += ORDER_INTERVAL_NANOS;
                LockSupport.parkNanos(Math.max(0, next - System.nanoTime()));
            }
        }, "rolling-deploy-order-flow");
        flow.start();

        String rolling = OrchestratedVenue.applyManifest(fixture, List.of("matching-member"));
        OrchestratedVenue.awaitDeployCompleted(fixture, rolling, DEPLOY_TIMEOUT);
        int sentBeforeTheEnd;
        synchronized (sent) {
            sentBeforeTheEnd = sent.size();
        }
        // A little more flow after the deploy, then the stragglers' reports.
        LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());
        flowing.set(false);
        flow.join();
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        Map<String, Character> outcome = new HashMap<>();
        for (final FixView message : client.capturedMessages()) {
            if (message.isSetField(FixTags.CL_ORD_ID) && message.isSetField(FixTags.EXEC_TYPE)) {
                outcome.putIfAbsent(message.getString(FixTags.CL_ORD_ID), message.getChar(FixTags.EXEC_TYPE));
            }
        }
        List<String> orders;
        synchronized (sent) {
            orders = List.copyOf(sent);
        }
        long acknowledged = orders.stream().filter(id -> outcome.get(id) != null && outcome.get(id) == '0').count();
        List<String> rejected = orders.stream().filter(id -> outcome.get(id) != null && outcome.get(id) == '8')
            .toList();
        long unacknowledged = orders.stream().filter(id -> !outcome.containsKey(id)).count();
        long acknowledgedAfter = orders.subList(sentBeforeTheEnd, orders.size()).stream()
            .filter(id -> outcome.get(id) != null && outcome.get(id) == '0').count();
        LOG.info("Rolling deploy of the matching cluster: {} orders sent, {} acknowledged, {} rejected, {} not "
            + "acknowledged; {} acknowledged after the deploy", orders.size(), acknowledged, rejected.size(),
            unacknowledged, acknowledgedAfter);

        assertThat(rejected).as("orders rejected at the FIX wire during the rolling deploy").isEmpty();
        assertThat(unacknowledged).as("orders never acknowledged (lost)").isZero();
        assertThat(acknowledgedAfter).as("orders acknowledged after the deploy").isPositive();
    }

    private MediaDriver driver() {
        MediaDriver driver = mediaDriver;
        if (driver == null) {
            throw new IllegalStateException("no media driver");
        }
        return driver;
    }
}
