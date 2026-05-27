package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System test: simulated disconnect and graceful logout cancel open orders.
class CancelOnDisconnectSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient codClient;
    private FixTestClient codClient2;

    @AfterEach
    void cleanupAdditionalClients() {
        if (codClient != null) {
            codClient.stop();
            codClient = null;
        }
        if (codClient2 != null) {
            codClient2.stop();
            codClient2 = null;
        }
    }

    /// ST-027: CLIENT1 submits a resting buy. Verify it appears in market data.
    /// Simulate an unclean disconnect. Await market data showing empty book
    /// (order was cancelled on disconnect).
    @Test
    void uncleanDisconnectCancelsRestingOrders() {
        codClient = additionalOrderEntryClient("CODCLIENT");

        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Submit a resting buy via the COD client
        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("90").build());
        codClient.awaitExecReport(clOrdId, TIMEOUT);

        // Subscribe and verify the order appears in the book
        marketDataClient.subscribe("AAPL");
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasBidLevels(1)
                .hasBidAtPrice(new BigDecimal("90"), new BigDecimal("100"));

        // Simulate unclean disconnect (no Logout sent)
        codClient.simulateDisconnect();
        codClient = null;

        // Await market data showing the order was cancelled
        Message emptySnapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(emptySnapshot).hasSymbol("AAPL").hasEmptyBook();
    }

    /// ST-026: CLIENT1 submits resting orders, sends a clean Logout.
    /// Orders are cancelled (verified via market data showing empty book).
    @Test
    void cleanLogoutCancelsRestingOrders() {
        codClient = additionalOrderEntryClient("CODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        // Submit two resting buy orders
        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("88").build());
        codClient.awaitExecReport(id1, TIMEOUT);

        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("87").build());
        codClient.awaitExecReport(id2, TIMEOUT);

        // Subscribe and verify orders appear
        marketDataClient.subscribe("AAPL");
        marketDataClient.awaitSnapshotWith("AAPL", 2, 0, TIMEOUT);

        // Graceful logout
        codClient.stop();
        codClient = null;

        // Await market data showing empty book (orders cancelled on logout)
        Message emptySnapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(emptySnapshot).hasSymbol("AAPL").hasEmptyBook();
    }

    /// ST-218: Disconnecting one session does not cancel another session's orders.
    /// CODCLIENT1 and CODCLIENT2 each submit a resting buy. Disconnect CODCLIENT1.
    /// CODCLIENT2's order should survive (market data shows 1 bid level at 98).
    @Test
    void disconnectDoesNotCancelOtherSessionOrders() {
        codClient = additionalOrderEntryClient("CODCLIENT1");
        codClient2 = additionalOrderEntryClient("CODCLIENT2");

        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);

        // CODCLIENT1 submits buy 100@99
        codClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99").build());
        codClient.awaitExecReport(id1, TIMEOUT);

        // CODCLIENT2 submits buy 100@98
        codClient2.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("98").build());
        codClient2.awaitExecReport(id2, TIMEOUT);

        // Subscribe and verify 2 bid levels
        marketDataClient.subscribe("AAPL");
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 2, 0, TIMEOUT);
        assertThatSnapshot(snapshot).hasBidLevels(2);

        // Disconnect CODCLIENT1
        codClient.simulateDisconnect();
        codClient = null;

        // Await market data showing 1 bid level at 98 (CODCLIENT2's order survived)
        Message updatedSnapshot = marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(updatedSnapshot)
                .hasBidLevels(1)
                .hasBidAtPrice(new BigDecimal("98"), new BigDecimal("100"));
    }
}
