package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// Market-data depth snapshot tests on Topology B (Chronicle Queue, persistence enabled).
///
/// Mirrors `MarketDataDepthSystemTest` to verify that BookChanged events
/// survive SBE serialization and produce correct depth snapshots.
@Tag("system")
class TopologyBMarketDataDepthSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    /// Subscribe, rest a buy 100@99, snapshot shows 1 bid level at 99.
    @Test
    void snapshotUpdatesAfterOrderRests() {
        String id = uid();
        marketDataClient.subscribe("AAPL");

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("99").build());
        assertThat(orderEntryClient.awaitExecReport(id, TIMEOUT)).isNew().hasClOrdId(id);

        Message snap = marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL").hasBidLevels(1).hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"));
    }

    /// Three buy orders at different prices — snapshot shows 3 bid levels in descending order.
    @Test
    void depthLevelsCorrectInSnapshot() {
        marketDataClient.subscribe("AAPL");

        String id1 = uid(), id2 = uid(), id3 = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("97").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1')
                .orderType('2').quantity("200").price("98").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('1')
                .orderType('2').quantity("150").price("99").build());
        orderEntryClient.awaitExecReport(id3, TIMEOUT);

        Message snap = marketDataClient.awaitSnapshotWith("AAPL", 3, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL").hasBidLevels(3).hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("150"))
                .hasBidAtPrice(new BigDecimal("98"), new BigDecimal("200"))
                .hasBidAtPrice(new BigDecimal("97"), new BigDecimal("100"));
    }

    /// Rest then cancel an order — snapshot shows empty book afterwards.
    @Test
    void cancelledOrder_removedFromSnapshot() {
        String orderId = uid(), cancelId = uid();
        marketDataClient.subscribe("AAPL");

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("95").build());
        orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .origClOrdId(orderId).clOrdId(cancelId).symbol("AAPL").side('1').build());
        orderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        assertThatSnapshot(marketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT))
                .hasSymbol("AAPL").hasEmptyBook();
    }

    /// Resting bid and ask from two sessions — snapshot shows 1 bid and 1 ask level.
    @Test
    void snapshotWithBothBidAndAsk() {
        FixTestClient client2 = additionalOrderEntryClient("TBCLIENT2");
        try {
            String buyId = uid(), sellId = uid();
            marketDataClient.subscribe("AAPL");

            orderEntryClient.send(NewOrderSingleBuilder.create()
                    .clOrdId(buyId).symbol("AAPL").side('1')
                    .orderType('2').quantity("100").price("99").build());
            orderEntryClient.awaitExecReport(buyId, TIMEOUT);

            client2.send(NewOrderSingleBuilder.create()
                    .clOrdId(sellId).symbol("AAPL").side('2')
                    .orderType('2').quantity("100").price("101").build());
            client2.awaitExecReport(sellId, TIMEOUT);

            Message snap = marketDataClient.awaitSnapshotWith("AAPL", 1, 1, TIMEOUT);
            assertThatSnapshot(snap)
                    .hasSymbol("AAPL").hasBidLevels(1).hasAskLevels(1)
                    .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("100"))
                    .hasAskAtPrice(new BigDecimal("101"), new BigDecimal("100"));
        } finally {
            client2.stop();
        }
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
