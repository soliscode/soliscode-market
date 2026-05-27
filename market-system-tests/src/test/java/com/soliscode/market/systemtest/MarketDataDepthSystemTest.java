package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System test: book depth snapshot reflects resting orders, updates after cancel.
class MarketDataDepthSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// ST-014: Subscribe to AAPL, send a buy limit 100@99, await snapshot showing
    /// a bid at price 99 with size 100.
    @Test
    void snapshotUpdatesAfterOrderRests() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        marketDataClient.subscribe("AAPL");

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build();
        orderEntryClient.send(nos);

        Message ack = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(ack).isNew().hasClOrdId(clOrdId);

        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"));
    }

    /// ST-016: Three buy orders at different prices. Snapshot has 3 bid levels
    /// in descending price order.
    @Test
    void depthLevelsCorrectInSnapshot() {
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        String id3 = UUID.randomUUID().toString().substring(0, 8);

        marketDataClient.subscribe("AAPL");

        // Submit three buy limit orders at different prices
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("97").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("200").price("98").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('1').orderType('2')
                .quantity("150").price("99").build());
        orderEntryClient.awaitExecReport(id3, TIMEOUT);

        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 3, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(3)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("150"))
                .hasBidAtPrice(new BigDecimal("98"), new BigDecimal("200"))
                .hasBidAtPrice(new BigDecimal("97"), new BigDecimal("100"));
    }

    /// Submit a resting order then cancel it. Snapshot should show zero levels.
    @Test
    void cancelledOrder_removedFromSnapshot() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        marketDataClient.subscribe("AAPL");

        // Submit a resting buy
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("95").build());
        orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // Confirm it appears in the snapshot
        marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        // Cancel the order
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .origClOrdId(clOrdId).clOrdId(cancelId).symbol("AAPL").side('1').build());
        orderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        // Snapshot should now show an empty book
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(snapshot).hasSymbol("AAPL").hasEmptyBook();
    }

    /// ST-210: Submit a buy and a sell from different sessions. Snapshot should
    /// show 1 bid level and 1 ask level.
    @Test
    void snapshotWithBothBidAndAsk() {
        FixTestClient client2 = additionalOrderEntryClient("CLIENT2");
        try {
            String buyId = UUID.randomUUID().toString().substring(0, 8);
            String sellId = UUID.randomUUID().toString().substring(0, 8);

            marketDataClient.subscribe("AAPL");

            // CLIENT1 posts a resting buy at 99
            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                    .quantity("100").price("99").build());
            orderEntryClient.awaitExecReport(buyId, TIMEOUT);

            // CLIENT2 posts a resting sell at 101
            client2.send(NewOrderSingleBuilder.create()
                    .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                    .quantity("100").price("101").build());
            client2.awaitExecReport(sellId, TIMEOUT);

            Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
            assertThatSnapshot(snapshot)
                    .hasSymbol("AAPL")
                    .hasBidLevels(1)
                    .hasAskLevels(1)
                    .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"))
                    .hasAskAtPrice(new BigDecimal("101"), new BigDecimal("100"));
        } finally {
            client2.stop();
        }
    }

    /// ST-212: Three sell orders at different prices, cancel the middle one.
    /// Snapshot should show only the remaining two ask levels.
    @Test
    void cancelRemovesCorrectLevelFromMultiLevelBook() {
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        String id3 = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        marketDataClient.subscribe("AAPL");

        // Submit three sell orders at ascending prices
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("101").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("102").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("103").build());
        orderEntryClient.awaitExecReport(id3, TIMEOUT);

        // Confirm 3 ask levels present
        marketDataClient.awaitSnapshotWith("AAPL", 0, 3, TIMEOUT);

        // Cancel the middle order (@ 102)
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .origClOrdId(id2).clOrdId(cancelId).symbol("AAPL").side('2').build());
        orderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        // Snapshot should show 2 ask levels: 101 and 103
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 2, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasAskLevels(2)
                .hasAskAtPrice(new BigDecimal("101"), new BigDecimal("100"))
                .hasAskAtPrice(new BigDecimal("103"), new BigDecimal("100"));
    }
}
