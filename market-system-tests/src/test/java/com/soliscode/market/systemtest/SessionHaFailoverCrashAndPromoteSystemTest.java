/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;

/// Crash-and-promote system test for session-layer HA failover (T-0003 / Feature 014).
///
/// Verifies the full recovery path:
///   1. Context 1: a resting buy order is placed and acknowledged.
///   2. Context 1 is stopped (crash simulation).
///   3. Context 2 starts with the same persistence directories.
///   4. `OrderContextStore.replay()` rebuilds session context from the context log.
///   5. `EventLogCatchUpReader.catchUp()` rebuilds fill tracking from the event log.
///   6. A new FIX client submits a crossing sell against the resting order.
///   7. The fill confirms that the resting order survived failover.
///
/// Uses the `session-restart-test` profile (CompIDs SRMARKET / ARTIOSRCLIENT1 /
/// ARTIOSRCLIENT2) to avoid global registry collisions with other running
/// test contexts.
///
/// T-0131 — transport migrated to Artio. Each programmatically-booted context
/// has its own embedded `MediaDriver` bean (`ArtioInfrastructureConfiguration
/// .aeronMediaDriver`); the test grabs the driver via `ctx.getBean(MediaDriver
/// .class)` and constructs an `ArtioFixTestClient` against that context's
/// Aeron directory.
@Tag("system")
class SessionHaFailoverCrashAndPromoteSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "SRMARKET";
    private static final String CLIENT1_COMP_ID   = "ARTIOSRCLIENT1";
    private static final String CLIENT2_COMP_ID   = "ARTIOSRCLIENT2";

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Places a resting buy in Context 1, stops Context 1, starts Context 2 with
    /// the same persistence paths, replays context and event logs, then submits a
    /// crossing sell from a new client and verifies a fill is received.
    @Test
    void restingOrderSurvivesSessionFailover() throws Exception {
        Path dir = Files.createTempDirectory("sf-session-");
        String commandLogPath = dir + "/commands";
        String eventLogPath   = dir + "/events";
        String snapshotPath   = dir + "/snapshots";

        String buyClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: open market and place a resting buy ----
        int oePort1 = SharedPortAllocator.allocate();
        int mdPort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        try {
            ctx1.getBean(MarketStateManager.class).open();

            ArtioFixTestClient client1 = startClient(ctx1, oePort1, CLIENT1_COMP_ID);
            try {
                // Place a resting buy at price 100, qty 10
                client1.send(ArtioNewOrderSingleBuilder.create()
                        .clOrdId(buyClOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("100")
                        .build(), buyClOrdId);
                client1.awaitExecReport(buyClOrdId, TIMEOUT);
            } finally {
                client1.stop();
            }
        } finally {
            ctx1.close();
        }

        // Allow Chronicle Queue memory-mapped files to flush before Context 2 opens them
        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: recover and execute against the resting order ----
        int oePort2 = SharedPortAllocator.allocate();
        int mdPort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        try {
            // Recovery (OrderContextStore replay + matching event-log
            // catch-up + recovery-complete flag + orderId-counter re-seed)
            // runs automatically in SessionContextRecoveryHook at context
            // startup under the Artio session layer.
            ctx2.getBean(MarketStateManager.class).open();

            // Step 5: new client submits a crossing sell against the resting buy
            String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);
            ArtioFixTestClient client2 = startClient(ctx2, oePort2, CLIENT2_COMP_ID);
            try {
                client2.send(ArtioNewOrderSingleBuilder.create()
                        .clOrdId(sellClOrdId).symbol("AAPL").side('2')
                        .orderType('2').quantity("10").price("100")
                        .build(), sellClOrdId);

                // Verify fill — proves the resting order survived the failover
                FixView fillReport =
                        client2.awaitExecReportWithType(sellClOrdId, 'F', TIMEOUT);
                Assertions.assertThat(fillReport)
                        .as("crossing sell must fill against the resting buy that survived failover")
                        .isNotNull();
            } finally {
                client2.stop();
            }
        } finally {
            ctx2.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("session-restart-test")
                .web(WebApplicationType.NONE)
                .run(
                        "--market.order-entry.port=" + oePort,
                        "--market.market-data.port=" + mdPort,
                        "--market.persistence.command-log-path=" + commandLogPath,
                        "--market.persistence.event-log-path=" + eventLogPath,
                        "--market.persistence.snapshot-path=" + snapshotPath,
                        "--market.persistence.enabled=true");
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue,
            final int port, final String clientCompId) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, clientCompId, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                venue.getBean(MediaDriver.class).aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        // T-0200: the engine answers the Logon before the venue's library acquires the session, and
        // a message sent in that window is dropped (NO_MESSAGE_REPLAY, #155) — so the resting buy
        // (ctx1) or the crossing sell (ctx2) intermittently vanished and its report never came.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, clientCompId, Duration.ofSeconds(10));
        return client;
    }

}
