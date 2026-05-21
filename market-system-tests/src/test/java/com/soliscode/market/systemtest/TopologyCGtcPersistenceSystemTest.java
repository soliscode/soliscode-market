package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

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
/// The shared `restart-test` profile (`RCMARKET` / `RCCLIENT1`)
/// provides the persistence-enabled MULTI_PROCESS_LOCAL topology used
/// by the existing `PersistenceRestartSystemTest`. This test uses a
/// distinct CompID pair (`GCMARKET` / `GCCLIENT1`) to keep QFJ's
/// static-registry clear of overlap with that test.
@Tag("system")
class TopologyCGtcPersistenceSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "RCCLIENT1";

    /// Submits a GTC LIMIT in context 1, restarts (context 2) sharing
    /// the same persistence directories, reconnects with the SAME
    /// senderCompID (a brand-new sessionId is allocated), then issues
    /// an OrderCancelRequest with the original ClOrdID.
    ///
    /// Verifies the end-to-end cross-process recovery rail introduced
    /// by ADR 020 / T-0056 (post-T-0025): the durable
    /// `OrderContextLogWriter` rebuilds the session-side context map
    /// on restart so `findByCompIdAndClOrdId(senderCompID, clOrdID)`
    /// resolves; the consumer-side fallback in
    /// `SessionResponsePoller.routeToSession` then dispatches the
    /// matching layer's `ExecType=Canceled` reply to the
    /// participant's fresh `sessionId` via
    /// `SessionRegistry.sessionIdForCompId(senderCompID)`. Both gaps
    /// must be fixed for this test to pass: Gap 1 alone would let
    /// the cancel command translate but the response ER would be
    /// dropped; Gap 2 alone would have nowhere to look up the order.
    @Test
    void should_preserveGtcOwnership_acrossProcessRestart_byOriginalCompId() throws Exception {
        Path dir = Files.createTempDirectory("gc-gtc-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place a GTC ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(oePort1);

            // GTC limit buy at 1 — rests (no counter-party).
            Message gtc = NewOrderSingleBuilder.create()
                    .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("1").build();
            gtc.setInt(quickfix.field.TimeInForce.FIELD, 1); // GTC
            client1.send(gtc);
            Message ack = client1.awaitExecReport(gtcClOrdId, TIMEOUT);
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
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            // Per ADR 020, recovery is now wired automatically:
            // `SessionContextRecoveryHook` runs on bean construction,
            // attaching the durable `OrderContextLogWriter`,
            // replaying the context log, and then driving
            // `EventLogCatchUpReader.catchUp()` — all before
            // `OrderEntryFIXAcceptor.start()` opens the FIX listener.
            // No explicit invocation is needed in the test.
            // Reconnect under the same SenderCompID — the new context
            // assigns this CompID a brand-new sessionId.
            client2 = startClient(oePort2);

            String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(OrderCancelRequestBuilder.create()
                    .origClOrdId(gtcClOrdId).clOrdId(cancelClOrdId)
                    .symbol("AAPL").side('1').build());

            // Post-ADR-020 behaviour: cross-process cancel-by-ClOrdID
            // succeeds end-to-end. The cancel ER (ExecType=4 Canceled)
            // arrives at the reconnected client via the
            // SessionResponsePoller fallback that resolves the live
            // sessionId from the senderCompID on the surviving
            // OrderContext.
            Message canceled = client2.awaitExecReportWithType(cancelClOrdId, '4', TIMEOUT);
            assertThat(execType(canceled))
                    .as("cross-process cancel-by-ClOrdID resolves via "
                            + "OrderContextStore.findByCompIdAndClOrdId after replay; "
                            + "the cancel ER reaches the reconnected client via the "
                            + "SessionResponsePoller fallback (ADR 020).")
                    .isEqualTo('4');
        } finally {
            if (client2 != null) {
                client2.stop();
            }
            ctx2.close();
        }
    }

    /// Submits a GTC and asserts it is still on the book after the
    /// process restart by sending a crossing sell from a different
    /// SenderCompID and observing a fill on the new sell. The fill
    /// proves the GTC buy was recovered into the book.
    @Test
    void should_preserveGtcOnBook_acrossProcessRestart() throws Exception {
        Path dir = Files.createTempDirectory("gc-gtc-rest-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place a GTC bid at 1 ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(oePort1);

            Message gtc = NewOrderSingleBuilder.create()
                    .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("1").build();
            gtc.setInt(quickfix.field.TimeInForce.FIELD, 1); // GTC
            client1.send(gtc);
            client1.awaitExecReport(gtcClOrdId, TIMEOUT);
        } finally {
            if (client1 != null) {
                client1.stop();
            }
            ctx1.close();
        }

        LockSupport.parkNanos(500_000_000L);

        // ---- Context 2: prove the GTC is still on the book ----
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(oePort2);

            // Crossing sell at price 1 — should hit the recovered GTC
            // and produce a fill on the sell side.
            String sellClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(NewOrderSingleBuilder.create()
                    .clOrdId(sellClOrdId).symbol("AAPL").side('2')
                    .orderType('2').quantity("10").price("1").build());

            Message fill = client2.awaitExecReportWithType(sellClOrdId, 'F', TIMEOUT);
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
}
