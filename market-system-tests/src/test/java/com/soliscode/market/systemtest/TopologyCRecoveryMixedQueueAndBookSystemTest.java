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

import com.soliscode.market.app.MarketApplication;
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

/// T-0056 / ADR 020 edge-case test — restart with MIXED resting
/// state: a GTC LIMIT in `OrderBook` plus a STAGED MOC held in
/// `AuctionPendingQueue`. Both rails (matching-side
/// `MatchingRecoveryCoordinator` command-log replay for the
/// queue + book; session-side `OrderContextLogWriter` replay for
/// ownership) restore correctly across the restart, and both
/// orders are cancellable via the senderCompID-keyed lookup
/// after reconnect on a fresh sessionId.
///
/// Pattern: programmatic dual-context with STAGED entry policy
/// (modelled on `TopologyCStagedAuctionRecoverySystemTest`).
///
/// T-0131 — transport migrated to Artio. The test method owns the
/// Aeron `MediaDriver`; both Spring contexts (ctx1 / ctx2) connect
/// via `--market.artio.external-driver=true
/// --market.artio.aeron-directory=<dir>`.
@Tag("system")
class TopologyCRecoveryMixedQueueAndBookSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";

    /// Submits one GTC LIMIT (rests on OrderBook) and one STAGED
    /// MOC (held in AuctionPendingQueue) in context 1. Restarts.
    /// In context 2, reconnects with the SAME senderCompID on a
    /// fresh sessionId and cancels both orders via their original
    /// ClOrdIDs. Each cancel must succeed end-to-end
    /// (`ExecType=Canceled`).
    @Test
    @DisplayName("recovers book and apq orders across restart")
    void recoversBookAndApqOrdersAcrossRestart() throws Exception {
        Path dir = Files.createTempDirectory("rc-mixed-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);
        String mocClOrdId = UUID.randomUUID().toString().substring(0, 8);

        MediaDriver mediaDriver = launchMediaDriver("rc-mixed");
        try {
            String aeronDir = mediaDriver.aeronDirectoryName();

            // ---- Context 1: place a GTC LIMIT and a STAGED MOC ----
            int oePort1 = SharedPortAllocator.allocate();
            int mdPort1 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx1 = startContext(
                    oePort1, mdPort1, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client1 = null;
            try {
                ctx1.getBean(MarketStateManager.class).open();
                client1 = startClient(ctx1, oePort1, aeronDir);

                // GTC LIMIT buy at 1 — rests in OrderBook (no contra side
                // in CONTINUOUS; price=1 is well below any real liquidity).
                Encoder gtc = ArtioNewOrderSingleBuilder.create()
                        .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                        .orderType('2').quantity("10").price("1")
                        .timeInForce('1') // GTC
                        .build();
                client1.send(gtc);
                assertThat(execType(client1.awaitExecReport(gtcClOrdId, TIMEOUT)))
                        .as("GTC LIMIT accepted into OrderBook").isEqualTo('0');

                // STAGED MOC sell — held in AuctionPendingQueue under the
                // STAGED entry policy until the closing-auction drain.
                Encoder moc = ArtioNewOrderSingleBuilder.create()
                        .clOrdId(mocClOrdId).symbol("AAPL").side('2')
                        .orderType('1').quantity("100")
                        .timeInForce('5') // CLO
                        .build();
                client1.send(moc);
                assertThat(execType(client1.awaitExecReport(mocClOrdId, TIMEOUT)))
                        .as("STAGED MOC accepted into AuctionPendingQueue")
                        .isEqualTo('0');
            } finally {
                if (client1 != null) {
                    client1.stop();
                }
                ctx1.close();
            }

            LockSupport.parkNanos(500_000_000L);

            // ---- Context 2: reconnect (fresh sessionId), cancel both
            //      orders via original ClOrdIDs ----
            int oePort2 = SharedPortAllocator.allocate();
            int mdPort2 = SharedPortAllocator.allocate();
            ConfigurableApplicationContext ctx2 = startContext(
                    oePort2, mdPort2, aeronDir,
                    commandLogPath, eventLogPath, snapshotPath);
            ArtioFixTestClient client2 = null;
            try {
                ctx2.getBean(MarketStateManager.class).open();
                client2 = startClient(ctx2, oePort2, aeronDir);

                // Cancel the GTC LIMIT (resides on OrderBook).
                String cancelGtcClOrdId = UUID.randomUUID().toString().substring(0, 8);
                client2.send(ArtioOrderCancelRequestBuilder.create()
                        .origClOrdId(gtcClOrdId).clOrdId(cancelGtcClOrdId)
                        .symbol("AAPL").side('1').build());
                assertThat(execType(client2.awaitExecReportWithType(
                                cancelGtcClOrdId, '4', TIMEOUT)))
                        .as("recovered GTC LIMIT cancelable via senderCompID lookup")
                        .isEqualTo('4');

                // Cancel the STAGED MOC (resides in AuctionPendingQueue).
                String cancelMocClOrdId = UUID.randomUUID().toString().substring(0, 8);
                client2.send(ArtioOrderCancelRequestBuilder.create()
                        .origClOrdId(mocClOrdId).clOrdId(cancelMocClOrdId)
                        .symbol("AAPL").side('2').build());
                assertThat(execType(client2.awaitExecReportWithType(
                                cancelMocClOrdId, '4', TIMEOUT)))
                        .as("recovered STAGED MOC cancelable via senderCompID lookup")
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
                // T-0131: point all Spring contexts at the same test-JVM
                // MediaDriver via external-driver.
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
}
