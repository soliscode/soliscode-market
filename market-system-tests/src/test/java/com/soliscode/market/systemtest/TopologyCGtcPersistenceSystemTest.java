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

import static org.assertj.core.api.Assertions.assertThat;

/// Feature 035 / TT-9 (Topology B/C cross-restart) — verifies cross-
/// session GTC ownership across a simulated process restart, exercising
/// the senderCompID-keyed `OrderContextStore.findByCompIdAndClOrdId`
/// rail (Rule GTC-4).
///
/// Modelled on `PersistenceRestartSystemTest` (programmatic dual-context
/// in one JVM with shared persistence directories — semantically
/// equivalent to a real cross-process restart). The reconnect uses the
/// SAME senderCompID but a fresh sessionId is allocated by the new
/// context, exercising the senderCompID-based ownership lookup.
///
/// Uses the shared `restart-test` profile with CompID `ARTIORCCLIENT1`.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCGtcPersistenceSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "ARTIORCCLIENT1";

    private static final int OE_INBOUND_STREAM_ID  = 13;
    private static final int OE_OUTBOUND_STREAM_ID = 14;

    /// Submits a GTC LIMIT in context 1, restarts (context 2) sharing
    /// the same persistence directories, reconnects with the SAME
    /// senderCompID (a brand-new sessionId is allocated), then issues
    /// an OrderCancelRequest with the original ClOrdID.
    @Test
    @DisplayName("should preserve gtc ownership across process restart by original comp id")
    void shouldPreserveGtcOwnershipAcrossProcessRestartByOriginalCompId() throws Exception {
        Path dir = Files.createTempDirectory("gc-gtc-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place a GTC ----
        int oePort1 = SharedPortAllocator.allocate();
        int mdPort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));

            // GTC limit buy at 1 — rests (no counter-party).
            client1.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("1")
                    .timeInForce('1') // GTC
                    .build(), gtcClOrdId);
            FixView ack = client1.awaitExecReport(gtcClOrdId, TIMEOUT);
            assertThat(execType(ack))
                    .as("GTC accepted in context 1")
                    .isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        // Allow Chronicle Queue mmap files to flush.
        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: same persistence dirs; new sessionId for the
        //      same SenderCompID; cancel via the original ClOrdID ----
        int oePort2 = SharedPortAllocator.allocate();
        int mdPort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));

            String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(ArtioOrderCancelRequestBuilder.create()
                    .origClOrdId(gtcClOrdId).clOrdId(cancelClOrdId)
                    .symbol("AAPL").side('1').build(), cancelClOrdId);

            FixView canceled = client2.awaitExecReportWithType(cancelClOrdId, '4', TIMEOUT);
            assertThat(execType(canceled))
                    .as("cross-process cancel-by-ClOrdID resolves via "
                            + "OrderContextStore.findByCompIdAndClOrdId after replay "
                            + "(ADR 020).")
                    .isEqualTo('4');
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    /// T-0148 / ADR-020 regression — same flow as
    /// [#shouldPreserveGtcOwnershipAcrossProcessRestartByOriginalCompId],
    /// but the restarted venue logs on a DECOY participant first so the
    /// reconnecting owner receives a DIFFERENT intSessionId than the one
    /// encoded in the recovered order's orderId. The CANCELLED
    /// ExecutionReport must still reach the owner — via the outbound
    /// poller's participant-CompID fallback (before T-0148 the event
    /// routed to the stale id and was dropped, or hit the decoy).
    @Test
    @DisplayName("should route recovered order events when int session id differs after restart")
    void shouldRouteRecoveredOrderEventsWhenIntSessionIdDiffersAfterRestart() throws Exception {
        Path dir = Files.createTempDirectory("gc-gtc-adr020-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";
        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);

        int oePort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));
            client1.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("1")
                    .timeInForce('1')
                    .build(), gtcClOrdId);
            assertThat(execType(client1.awaitExecReport(gtcClOrdId, TIMEOUT))).isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        int oePort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, SharedPortAllocator.allocate(), commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient decoy = null;
        ArtioFixTestClient owner = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            MediaDriver driver = ctx2.getBean(MediaDriver.class);

            // Decoy consumes the first post-restart intSessionId, so the
            // owner's id differs from the recovered order's encoded id.
            decoy = new ArtioFixTestClient(
                    "localhost", oePort2, "ARTIORCCLIENT2", ACCEPTOR_COMP_ID,
                    ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                    driver.aeronDirectoryName());
            decoy.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
            decoy.start();
            ArtioVenueSessions.awaitAcquired(ctx2, ACCEPTOR_COMP_ID, "ARTIORCCLIENT2", Duration.ofSeconds(10));

            owner = startClient(ctx2, oePort2, driver);
            String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);
            owner.send(ArtioOrderCancelRequestBuilder.create()
                    .origClOrdId(gtcClOrdId).clOrdId(cancelClOrdId)
                    .symbol("AAPL").side('1').build(), cancelClOrdId);

            FixView canceled = owner.awaitExecReportWithType(cancelClOrdId, '4', TIMEOUT);
            assertThat(execType(canceled))
                    .as("CANCELLED for a recovered order must reach the owner via "
                            + "the ADR-020 participant-CompID fallback even though "
                            + "the encoded intSessionId is stale (T-0148)")
                    .isEqualTo('4');
        } finally {
            if (decoy != null) {
                decoy.stop();
            }
            if (owner != null) {
                owner.stop();
            }
            ctx2.close();
        }
    }

    /// Submits a GTC and asserts it is still on the book after the
    /// process restart by sending a crossing sell from the same
    /// SenderCompID and observing a fill on the new sell. The fill
    /// proves the GTC buy was recovered into the book.
    @Test
    @DisplayName("should preserve gtc on book across process restart")
    void shouldPreserveGtcOnBookAcrossProcessRestart() throws Exception {
        Path dir = Files.createTempDirectory("gc-gtc-rest-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place a GTC bid at 1 ----
        int oePort1 = SharedPortAllocator.allocate();
        int mdPort1 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(ctx1, oePort1, ctx1.getBean(MediaDriver.class));

            client1.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("1")
                    .timeInForce('1') // GTC
                    .build(), gtcClOrdId);
            client1.awaitExecReport(gtcClOrdId, TIMEOUT);
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: prove the GTC is still on the book ----
        int oePort2 = SharedPortAllocator.allocate();
        int mdPort2 = SharedPortAllocator.allocate();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        ArtioFixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(ctx2, oePort2, ctx2.getBean(MediaDriver.class));

            // Crossing sell at price 1 — should hit the recovered GTC
            // and produce a fill on the sell side.
            String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(sellClOrdId).symbol("AAPL").side('2')
                    .orderType('2').quantity("10").price("1").build(), sellClOrdId);

            FixView fill = client2.awaitExecReportWithType(sellClOrdId, 'F', TIMEOUT);
            assertThat(execType(fill))
                    .as("crossing sell fills against recovered GTC — GTC survived restart")
                    .isEqualTo('F');
        } finally {
            if (client2 != null) {
                client2.stop();
            }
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
                .profiles("restart-test")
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
                                                  final int port, final MediaDriver mediaDriver) {
        ArtioFixTestClient client = new ArtioFixTestClient(
                "localhost", port, CLIENT_COMP_ID, ACCEPTOR_COMP_ID,
                ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
                mediaDriver.aeronDirectoryName());
        client.libraryStreamIds(OE_INBOUND_STREAM_ID, OE_OUTBOUND_STREAM_ID);
        client.start();
        // T-0199: the first business message must not race the venue's session acquisition.
        ArtioVenueSessions.awaitAcquired(venue, ACCEPTOR_COMP_ID, CLIENT_COMP_ID, Duration.ofSeconds(10));
        return client;
    }


    private static char execType(final FixView m) {
        if (!m.isSetField(FixTags.EXEC_TYPE)) {
            throw new AssertionError("ExecType missing on " + m);
        }
        return m.getChar(FixTags.EXEC_TYPE);
    }
}
