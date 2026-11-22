/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.ArtioVenueSessions;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 / TT-9 (Topology B/C cross-restart, STAGED policy) —
/// verifies that a STAGED MOC submitted during CONTINUOUS and held in
/// `AuctionPendingQueue` is recovered across a simulated process
/// restart, then either cancellable or drainable into the closing
/// auction by the original SenderCompID on a fresh sessionId.
///
/// Modelled on `PersistenceRestartSystemTest` (programmatic dual-
/// context in one JVM with shared persistence directories — equivalent
/// to a real cross-process restart for the rails being exercised:
/// command-log replay re-enqueues the MOC into the queue;
/// senderCompID-keyed `OrderContextStore` lookup resolves ownership
/// across the new sessionId).
///
/// Uses the `restart-test` profile with the
/// `market.matching.auction.entry-policy=STAGED` CLI override.
///
/// T-0131 — transport migrated to Artio. The test method owns the
/// Aeron `MediaDriver`; both Spring contexts share it via
/// `--market.artio.external-driver=true
/// --market.artio.aeron-directory=<dir>`.
@Tag("system")
class TopologyCStagedAuctionRecoverySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";
    private static final int AAPL = 1;

    /// Submits a STAGED MOC during CONTINUOUS in context 1 — accepted
    /// with `ExecType=New`, held in `AuctionPendingQueue`. Restarts.
    /// In context 2, reconnects with the SAME SenderCompID (new
    /// sessionId) and issues an OrderCancelRequest with the original
    /// ClOrdID.
    ///
    /// Verifies the cross-process recovery rails introduced by ADR
    /// 020 / T-0056: matching-layer command-log replay re-enqueues
    /// the MOC into `AuctionPendingQueue`; session-layer
    /// `OrderContextStore` is rebuilt from the durable
    /// `OrderContextLogWriter` log (incl. `senderCompID`) by
    /// `SessionContextRecoveryHook` before the FIX listener opens;
    /// `findByCompIdAndClOrdId` resolves the cancel; the matching-
    /// layer cancel emits `ExecType=Cancelled`; the
    /// `SessionResponsePoller` consumer-side fallback dispatches the
    /// reply to the participant's fresh sessionId via
    /// `SessionRegistry.sessionIdForCompId`.
    @Test
    @DisplayName("should recover staged moc in auction pending queue across process restart")
    void shouldRecoverStagedMocInAuctionPendingQueueAcrossProcessRestart() throws Exception {
        Path dir = Files.createTempDirectory("sa-staged-cancel-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String mocClOrdId = UUID.randomUUID().toString().substring(0, 8);

        MediaDriver mediaDriver = launchMediaDriver("sa-staged-cancel");
        try {
            String aeronDir = mediaDriver.aeronDirectoryName();

            // ---- Context 1: stage a MOC during CONTINUOUS ----
            int oePort1 = SharedPortAllocator.allocate();
            int mdPort1 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx1 = startContext(
                    oePort1, mdPort1, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client1 = null;
            try {
                ctx1.getBean(MarketStateManager.class).open();
                client1 = startClient(ctx1, oePort1, aeronDir);

                Encoder moc = ArtioNewOrderSingleBuilder.create()
                        .clOrdId(mocClOrdId).symbol("AAPL").side('2')
                        .orderType('1').quantity("100")
                        .timeInForce('5') // CLO
                        .build();
                client1.send(moc);
                FixView ack = client1.awaitExecReport(mocClOrdId, TIMEOUT);
                assertThat(execType(ack))
                        .as("STAGED MOC accepted into AuctionPendingQueue during CONTINUOUS")
                        .isEqualTo('0');
            } finally {
                if (client1 != null) {
                    client1.stop();
                }
                ctx1.close();
            }

            LockSupport.parkNanos(500_000_000L);

            // ---- Context 2: cancel via the original ClOrdID + a fresh sessionId ----
            int oePort2 = SharedPortAllocator.allocate();
            int mdPort2 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx2 = startContext(
                    oePort2, mdPort2, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client2 = null;
            try {
                ctx2.getBean(MarketStateManager.class).open();
                client2 = startClient(ctx2, oePort2, aeronDir);

                String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);
                client2.send(ArtioOrderCancelRequestBuilder.create()
                        .origClOrdId(mocClOrdId).clOrdId(cancelClOrdId)
                        .symbol("AAPL").side('2').build());

                FixView canceled = client2.awaitExecReportWithType(cancelClOrdId, '4', TIMEOUT);
                assertThat(execType(canceled))
                        .as("cross-process cancel-by-ClOrdID resolves via senderCompID + "
                                + "AuctionPendingQueue recovery (ADR 020); ER reaches the "
                                + "reconnected client via the SessionResponsePoller fallback.")
                        .isEqualTo('4');
            } finally {
                if (client2 != null) {
                    client2.stop();
                }
                ctx2.close();
            }
        } finally {
            mediaDriver.close();
        }
    }

    /// Submits a STAGED MOC during CONTINUOUS, restarts, then in
    /// context 2 stages counter-side liquidity and drives the closing
    /// auction. The recovered STAGED MOC drains into the book at the
    /// PRE_CLOSE transition (matching-layer rail) and crosses with
    /// the LIMIT buy at uncross.
    @Test
    @DisplayName("should drain staged moc at pre close transition after recovery")
    void shouldDrainStagedMocAtPreCloseTransitionAfterRecovery() throws Exception {
        Path dir = Files.createTempDirectory("sa-staged-fill-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String mocClOrdId = UUID.randomUUID().toString().substring(0, 8);

        MediaDriver mediaDriver = launchMediaDriver("sa-staged-fill");
        try {
            String aeronDir = mediaDriver.aeronDirectoryName();

            // ---- Context 1: stage a MOC ----
            int oePort1 = SharedPortAllocator.allocate();
            int mdPort1 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx1 = startContext(
                    oePort1, mdPort1, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client1 = null;
            try {
                ctx1.getBean(MarketStateManager.class).open();
                client1 = startClient(ctx1, oePort1, aeronDir);

                Encoder moc = ArtioNewOrderSingleBuilder.create()
                        .clOrdId(mocClOrdId).symbol("AAPL").side('2')
                        .orderType('1').quantity("100")
                        .timeInForce('5') // CLO
                        .build();
                client1.send(moc);
                FixView ack = client1.awaitExecReport(mocClOrdId, TIMEOUT);
                assertThat(execType(ack)).isEqualTo('0');
            } finally {
                if (client1 != null) {
                    client1.stop();
                }
                ctx1.close();
            }

            LockSupport.parkNanos(500_000_000L);

            // ---- Context 2: counter-side liquidity then closing auction ----
            int oePort2 = SharedPortAllocator.allocate();
            int mdPort2 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx2 = startContext(
                    oePort2, mdPort2, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client2 = null;
            try {
                ctx2.getBean(MarketStateManager.class).open();
                client2 = startClient(ctx2, oePort2, aeronDir);

                // Counter-side: a LIMIT buy at 100 in CONTINUOUS.
                String buyClOrdId = UUID.randomUUID().toString().substring(0, 8);
                client2.send(ArtioNewOrderSingleBuilder.create()
                        .clOrdId(buyClOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("100").price("100").build());
                client2.awaitExecReport(buyClOrdId, TIMEOUT);

                // Drive CONTINUOUS → PRE_CLOSE (drain) → COLLECTING →
                // UNCROSSING. The matching-layer drain re-injects the
                // recovered MOC into the asks book; the counter-side
                // LIMIT buy crosses at clearing price 100.
                TradingScheduler scheduler = ctx2.getBean(TradingScheduler.class);
                scheduler.transition(AAPL, TradingState.PRE_CLOSE,
                        AuctionSubPhase.NONE);
                pause(150);
                scheduler.transition(AAPL, TradingState.CLOSING_AUCTION,
                        AuctionSubPhase.COLLECTING);
                pause(150);
                scheduler.transition(AAPL, TradingState.CLOSING_AUCTION,
                        AuctionSubPhase.UNCROSSING);
                pause(500);

                // The contra leg of the cross — the LIMIT buy submitted
                // in context 2 — receives `ExecType=Trade` proving the
                // recovered staged MOC drained and crossed at uncross.
                FixView buyFill = client2.awaitExecReportWithType(buyClOrdId, 'F', TIMEOUT);
                assertThat(execType(buyFill))
                        .as("LIMIT buy crosses with recovered staged MOC at closing uncross")
                        .isEqualTo('F');

                // The MOC owner's own fill ER — `client2` reconnected
                // under the same `senderCompID` as the original MOC
                // submitter — must also receive `ExecType=Trade` for
                // `mocClOrdId`.
                FixView mocFill = client2.awaitExecReportWithType(mocClOrdId, 'F', TIMEOUT);
                assertThat(execType(mocFill))
                        .as("recovered MOC fill ER (ExecType=Trade, ClOrdID=mocClOrdId) "
                                + "reaches the reconnected client (ADR 020 + ADR 022)")
                        .isEqualTo('F');
            } finally {
                if (client2 != null) {
                    client2.stop();
                }
                ctx2.close();
            }
        } finally {
            mediaDriver.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static MediaDriver launchMediaDriver(final String tag) {
        Path aeronDir = Path.of("/tmp", "aeron-" + tag + "-" + UUID.randomUUID());
        return MediaDriver.launchEmbedded(
                new MediaDriver.Context()
                        .aeronDirectoryName(aeronDir.toString())
                        .threadingMode(ThreadingMode.SHARED)
                        .dirDeleteOnStart(true)
                        .dirDeleteOnShutdown(true));
    }

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort, final String aeronDir,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(toArgs(oePort, mdPort, aeronDir,
                        commandLogPath, eventLogPath, snapshotPath));
    }

    private static String[] toArgs(final int oePort, final int mdPort, final String aeronDir,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        return List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + mdPort,
                "--market.persistence.command-log-path=" + commandLogPath,
                "--market.persistence.event-log-path=" + eventLogPath,
                "--market.persistence.snapshot-path=" + snapshotPath,
                "--market.persistence.enabled=true",
                "--market.matching.auction.entry-policy=STAGED",
                "--market.artio.external-driver=true",
                "--market.artio.aeron-directory=" + aeronDir
        ).toArray(new String[0]);
    }

    private static ArtioFixTestClient startClient(final ConfigurableApplicationContext venue,
                                                  final int port, final String aeronDir) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, CLIENT_COMP_ID, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                aeronDir);
        client.libraryStreamIds(13, 14);
        client.start();
        // T-0199: the first business message must not race the venue's session acquisition.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, CLIENT_COMP_ID, Duration.ofSeconds(10));
        return client;
    }


    private static char execType(final FixView view) {
        if (!view.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType missing on " + view);
        }
        return view.getString(FixTags.EXEC_TYPE).charAt(0);
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
