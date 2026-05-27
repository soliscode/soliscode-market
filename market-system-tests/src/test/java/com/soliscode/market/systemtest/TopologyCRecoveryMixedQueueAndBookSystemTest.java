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

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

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
@Tag("system")
class TopologyCRecoveryMixedQueueAndBookSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    private static final String ACCEPTOR_COMP_ID = "RCMARKET";
    private static final String CLIENT_COMP_ID = "RCCLIENT1";

    /// Submits one GTC LIMIT (rests on OrderBook) and one STAGED
    /// MOC (held in AuctionPendingQueue) in context 1. Restarts.
    /// In context 2, reconnects with the SAME senderCompID on a
    /// fresh sessionId and cancels both orders via their original
    /// ClOrdIDs. Each cancel must succeed end-to-end
    /// (`ExecType=Canceled`).
    @Test
    void recoversBookAndApqOrders_acrossRestart() throws Exception {
        Path dir = Files.createTempDirectory("rc-mixed-");
        String commandLogPath = dir + "/commands";
        String eventLogPath = dir + "/events";
        String snapshotPath = dir + "/snapshots";

        String gtcClOrdId = UUID.randomUUID().toString().substring(0, 8);
        String mocClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // ---- Context 1: place a GTC LIMIT and a STAGED MOC ----
        int oePort1 = findFreePort();
        int mdPort1 = findFreePort();
        ConfigurableApplicationContext ctx1 = startContext(
                oePort1, mdPort1, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client1 = null;
        try {
            ctx1.getBean(MarketStateManager.class).open();
            client1 = startClient(oePort1);

            // GTC LIMIT buy at 1 — rests in OrderBook (no contra side
            // in CONTINUOUS; price=1 is well below any real liquidity).
            Message gtc = NewOrderSingleBuilder.create()
                    .clOrdId(gtcClOrdId).symbol("AAPL").side('1')
                    .orderType('2').quantity("10").price("1").build();
            gtc.setInt(quickfix.field.TimeInForce.FIELD, 1); // GTC
            client1.send(gtc);
            assertThat(execType(client1.awaitExecReport(gtcClOrdId, TIMEOUT)))
                    .as("GTC LIMIT accepted into OrderBook").isEqualTo('0');

            // STAGED MOC sell — held in AuctionPendingQueue under the
            // STAGED entry policy until the closing-auction drain.
            Message moc = NewOrderSingleBuilder.create()
                    .clOrdId(mocClOrdId).symbol("AAPL").side('2')
                    .orderType('1').quantity("100").build();
            moc.setInt(quickfix.field.TimeInForce.FIELD, 5); // CLO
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
        int oePort2 = findFreePort();
        int mdPort2 = findFreePort();
        ConfigurableApplicationContext ctx2 = startContext(
                oePort2, mdPort2, commandLogPath, eventLogPath, snapshotPath);
        FixTestClient client2 = null;
        try {
            ctx2.getBean(MarketStateManager.class).open();
            client2 = startClient(oePort2);

            // Cancel the GTC LIMIT (resides on OrderBook).
            String cancelGtcClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(OrderCancelRequestBuilder.create()
                    .origClOrdId(gtcClOrdId).clOrdId(cancelGtcClOrdId)
                    .symbol("AAPL").side('1').build());
            assertThat(execType(client2.awaitExecReportWithType(
                            cancelGtcClOrdId, '4', TIMEOUT)))
                    .as("recovered GTC LIMIT cancelable via senderCompID lookup")
                    .isEqualTo('4');

            // Cancel the STAGED MOC (resides in AuctionPendingQueue).
            String cancelMocClOrdId = UUID.randomUUID().toString().substring(0, 8);
            client2.send(OrderCancelRequestBuilder.create()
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
}
