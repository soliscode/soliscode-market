package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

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
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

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
/// Uses the dedicated `staged-restart-test` profile (`SAMARKET` /
/// `SACLIENT1`) which enables `market.matching.auction.entry-policy=STAGED`
/// alongside Chronicle-Queue persistence.
@Tag("system")
class TopologyCStagedAuctionRecoverySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "RCCLIENT1";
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
    void should_recoverStagedMoc_inAuctionPendingQueue_acrossProcessRestart() throws Exception {
        Path dir = Files.createTempDirectory("sa-staged-cancel-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String mocClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: stage a MOC during CONTINUOUS ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            // The persistence-restart profile boots instruments in their
            // matching-engine default state (CONTINUOUS in this build).
            client1 = startClient(oePort1);

            Message moc = NewOrderSingleBuilder.create()
                    .clOrdId(mocClOrdId).symbol("AAPL").side('2')
                    .orderType('1').quantity("100").build();
            moc.setInt(quickfix.field.TimeInForce.FIELD, 5); // CLO
            client1.send(moc);
            Message ack = client1.awaitExecReport(mocClOrdId, TIMEOUT);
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
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(oePort2);

            String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(OrderCancelRequestBuilder.create()
                    .origClOrdId(mocClOrdId).clOrdId(cancelClOrdId)
                    .symbol("AAPL").side('2').build());

            // Post-ADR-020 behaviour: cross-process cancel-by-ClOrdID
            // succeeds end-to-end. The MOC is removed from the
            // recovered `AuctionPendingQueue` and the cancel ER
            // (ExecType=4 Canceled) reaches the reconnected client
            // via the `SessionResponsePoller` fallback.
            Message canceled = client2.awaitExecReportWithType(cancelClOrdId, '4', TIMEOUT);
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
    }

    /// Submits a STAGED MOC during CONTINUOUS, restarts, then in
    /// context 2 stages counter-side liquidity and drives the closing
    /// auction. The recovered STAGED MOC drains into the book at the
    /// PRE_CLOSE transition (matching-layer rail) and crosses with
    /// the LIMIT buy at uncross. Asserts both fill ERs:
    ///
    /// 1. The LIMIT buy (submitted in context 2) receives
    ///    `ExecType=Trade` — proving the recovered staged MOC drained
    ///    from queue and crossed at uncross (ADR 020 / T-0056).
    /// 2. The MOC owner — same `senderCompID` reconnected on a fresh
    ///    `sessionId` in context 2 — receives `ExecType=Trade` for
    ///    `mocClOrdId`. This requires (a) ADR 020's senderCompID
    ///    fallback in `SessionResponsePoller` to route the matching
    ///    event to the reconnected client and (b) ADR 022 / T-0057's
    ///    `OrderIdAllocator` to ensure the MOC's `orderId` does not
    ///    collide with any context-2 fresh-allocated order, so the
    ///    `OrderContextStore.findByOrderId(...)` lookup resolves to
    ///    the MOC's context (carrying `mocClOrdId`) rather than to a
    ///    coincidentally-id'd fresh order.
    @Test
    void should_drainStagedMoc_atPreCloseTransition_afterRecovery() throws Exception {
        Path dir = Files.createTempDirectory("sa-staged-fill-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String mocClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: stage a MOC ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(oePort1);

            Message moc = NewOrderSingleBuilder.create()
                    .clOrdId(mocClOrdId).symbol("AAPL").side('2')
                    .orderType('1').quantity("100").build();
            moc.setInt(quickfix.field.TimeInForce.FIELD, 5); // CLO
            client1.send(moc);
            Message ack = client1.awaitExecReport(mocClOrdId, TIMEOUT);
            assertThat(execType(ack)).isEqualTo('0');
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: counter-side liquidity then closing auction ----
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(oePort2);

            // Counter-side: a LIMIT buy at 100 in CONTINUOUS.
            String buyClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(NewOrderSingleBuilder.create()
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
            Message buyFill = client2.awaitExecReportWithType(buyClOrdId, 'F', TIMEOUT);
            assertThat(execType(buyFill))
                    .as("LIMIT buy crosses with recovered staged MOC at closing uncross")
                    .isEqualTo('F');

            // The MOC owner's own fill ER — `client2` reconnected
            // under the same `senderCompID` as the original MOC
            // submitter — must also receive `ExecType=Trade` for
            // `mocClOrdId`. This is the strengthened assertion
            // T-0057 / ADR 022 unlocks: with the venue-wide
            // `OrderIdAllocator` in place, the MOC's `orderId` is
            // strictly above any context-2 fresh-allocated `orderId`,
            // so `OrderContextStore.findByOrderId(...)` resolves
            // unambiguously to the MOC's context and the fill ER
            // ships with the correct ClOrdID.
            Message mocFill = client2.awaitExecReportWithType(mocClOrdId, 'F', TIMEOUT);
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
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static ConfigurableApplicationContext startContext(
            final int oePort, final int mdPort,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        // Reuse `restart-test` profile (which is registered in
        // `TopologyBCConfiguration` to wire the SOCKET transport and
        // Chronicle Queue persistence) and override the auction entry
        // policy to STAGED via CLI args. Authoring a fresh
        // `staged-restart-test` profile would require updating
        // `TopologyBCConfiguration`'s `@Profile` list — a heavier
        // change than the test-time CLI override.
        return new SpringApplicationBuilder(MarketApplication.class)
                .bannerMode(Banner.Mode.OFF)
                .profiles("restart-test")
                .web(WebApplicationType.NONE)
                .run(toArgs(oePort, mdPort, commandLogPath, eventLogPath, snapshotPath));
    }

    private static String[] toArgs(final int oePort, final int mdPort,
            final String commandLogPath, final String eventLogPath, final String snapshotPath) {
        return List.of(
                "--market.order-entry.port=" + oePort,
                "--market.market-data.port=" + mdPort,
                "--market.persistence.command-log-path=" + commandLogPath,
                "--market.persistence.event-log-path=" + eventLogPath,
                "--market.persistence.snapshot-path=" + snapshotPath,
                "--market.persistence.enabled=true",
                "--market.matching.auction.entry-policy=STAGED"
        ).toArray(new String[0]);
    }

    private static FixTestClient startClient(final int port) {
        FixTestClient client = new FixTestClient(
                FixTestClient.buildInitiatorSettings(
                        port, CLIENT_COMP_ID, ACCEPTOR_COMP_ID),
                CLIENT_COMP_ID, ACCEPTOR_COMP_ID);
        client.start();
        return client;
    }

    private static int findFreePort() {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (IOException e) {
            throw new RuntimeException("Failed to find free port", e);
        }
    }

    private static char execType(final Message m) {
        try {
            return m.getChar(150);
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("ExecType missing on " + m, e);
        }
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }
}
