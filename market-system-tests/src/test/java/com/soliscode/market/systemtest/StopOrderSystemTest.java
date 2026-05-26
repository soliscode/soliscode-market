package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System tests for stop order behavior.
///
/// Covers stop-limit order acceptance (held in stop list, not visible in book)
/// and stop order triggering when the last trade price crosses the stop price.
class StopOrderSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    @AfterEach
    void stopAdditionalClients() {
        if (client2 != null) {
            client2.stop();
        }
    }

    /// ST-045: A stop-limit buy order is accepted with ExecType=New but does not
    /// appear in the order book. Market data should show no bid level for the
    /// stop order since it resides in the stop list until triggered.
    @Test
    void stopOrderAcceptedNotInBook() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Subscribe to market data for AAPL
        marketDataClient.subscribe("AAPL");

        // Submit a stop-limit buy: OrdType='4' (StopLimit), StopPx=101, Price=101
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('4')
                .quantity("100")
                .price("101")
                .stopPx(new BigDecimal("101"))
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // Stop-limit order is accepted
        assertThat(report)
                .isNew()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);

        // Place a visible sell order to produce a snapshot with an ask level
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("105")
                .build();

        orderEntryClient.send(sell);
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Await a snapshot that has the sell but no bid (stop order should not be in book)
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);

        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(0)
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("50"));
    }

    /// ST-044: A stop buy order triggers when the last trade price crosses the
    /// stop price. The stop order receives a second ExecType=New report when it
    /// is promoted from the stop list into the order book.
    ///
    /// Scenario:
    ///
    ///   - CLIENT1 submits a stop-limit buy at StopPx=101, Price=102
    ///   - CLIENT2 submits a sell limit at 100 (resting)
    ///   - CLIENT1 submits a buy limit at 100 — trades at 100 (last price = 100, below stop)
    ///   - CLIENT2 submits another sell at 101 (resting)
    ///   - CLIENT1 submits a buy at 101 — trades at 101 (last price = 101, triggers stop)
    ///   - Stop order is triggered: CLIENT1 receives second ExecType=New for the stop order
    @Test
    void stopOrderTwoNewReportsOnTrigger() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Step 1: CLIENT1 submits stop-limit buy: StopPx=101, Price=102
        Message stopOrder = NewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('4')
                .quantity("100")
                .price("102")
                .stopPx(new BigDecimal("101"))
                .build();

        orderEntryClient.send(stopOrder);
        Message stopAck = orderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT);
        assertThat(stopAck)
                .isNew()
                .hasClOrdId(stopClOrdId);

        // Step 2: CLIENT2 posts a sell at 100 (resting)
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        Message sell1 = NewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build();

        client2.send(sell1);
        client2.awaitExecReport(sell1Id, TIMEOUT);

        // Step 3: CLIENT1 buys at 100 — trades at 100 (last price = 100, below stop)
        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        Message buy1 = NewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build();

        orderEntryClient.send(buy1);
        Message buy1Fill = orderEntryClient.awaitExecReportWithType(buy1Id, 'F', TIMEOUT);
        assertThat(buy1Fill).isFill();

        // Step 4: CLIENT2 posts a sell at 101 (resting)
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        Message sell2 = NewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build();

        client2.send(sell2);
        client2.awaitExecReport(sell2Id, TIMEOUT);

        // Step 5: CLIENT1 buys at 101 — trades at 101 (last price = 101, triggers stop)
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        Message buy2 = NewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build();

        orderEntryClient.send(buy2);
        Message buy2Fill = orderEntryClient.awaitExecReportWithType(buy2Id, 'F', TIMEOUT);
        assertThat(buy2Fill).isFill();

        // Step 6: Stop order triggered — second ExecType=New arrives for the stop ClOrdID
        Message triggerReport = orderEntryClient.awaitExecReportWithType(
                stopClOrdId, '0', TIMEOUT);

        assertThat(triggerReport)
                .isNew()
                .hasClOrdId(stopClOrdId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-046: A sell stop-limit triggers when the last trade price falls
    /// through StopPx. Mirror of `.stopOrderTwoNewReportsOnTrigger()`
    /// for the sell side, exercising the `lowPx` branch of
    /// `StopList.checkTriggers`.
    @Test
    void sellStopTriggersOnPriceFall() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Step 1: CLIENT1 submits sell stop-limit at StopPx=99, Price=98
        Message stopOrder = NewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('2')
                .orderType('4')
                .quantity("100")
                .price("98")
                .stopPx(new BigDecimal("99"))
                .build();
        orderEntryClient.send(stopOrder);
        assertThat(orderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT)).isNew();

        /// Step 2: Set the last trade price to 100, then to 99 (triggering)
        /// by running CLIENT2 buy → CLIENT1 sell at decreasing prices.
        String resting1 = UUID.randomUUID().toString().substring(0, 8);
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(resting1)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build());
        client2.awaitExecReport(resting1, TIMEOUT);

        String firstHit = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(firstHit)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build());
        assertThat(orderEntryClient.awaitExecReportWithType(firstHit, 'F', TIMEOUT))
                .hasFillPrice(new BigDecimal("100"));

        // CLIENT2 buys at 99 (resting); CLIENT1 sells at 99 → trades at 99
        String resting2 = UUID.randomUUID().toString().substring(0, 8);
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(resting2)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("99")
                .build());
        client2.awaitExecReport(resting2, TIMEOUT);

        String triggerHit = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(triggerHit)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("99")
                .build());
        assertThat(orderEntryClient.awaitExecReportWithType(triggerHit, 'F', TIMEOUT))
                .hasFillPrice(new BigDecimal("99"));

        /// Step 3: Sell stop triggered — second ExecType=New on the stop ClOrdID.
        Message triggerReport = orderEntryClient.awaitExecReportWithType(
                stopClOrdId, '0', TIMEOUT);
        assertThat(triggerReport)
                .isNew()
                .hasClOrdId(stopClOrdId)
                .hasLeavesQty(new BigDecimal("100"));
    }

    /// ST-047: A stop-market buy order (OrdType=Stop, no Price) triggers and
    /// executes at the next available ask. Verifies the {@code STOP →
    /// MARKET} promotion path in `InstrumentProcessor.processTriggers`.
    @Test
    void stopMarketOrderTriggersAndExecutesImmediately() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Stop-market buy at StopPx=101 (no Price field)
        Message stopOrder = NewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('3') // FIX OrdType=3 (Stop / Stop Loss)
                .quantity("100")
                .stopPx(new BigDecimal("101"))
                .build();
        orderEntryClient.send(stopOrder);
        assertThat(orderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT)).isNew();

        // Resting ask at 102 — will be the trigger target after the stop fires
        String ask102Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(ask102Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("102")
                .build());
        client2.awaitExecReport(ask102Id, TIMEOUT);

        // Drive the last trade price up to 101 to trigger the stop
        String resting = UUID.randomUUID().toString().substring(0, 8);
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(resting)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build());
        client2.awaitExecReport(resting, TIMEOUT);

        String trigger = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(trigger)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build());
        // Trigger trade consumes the resting ask — we don't assert its exact
        // price here; the focus of this test is the stop-market promotion
        // that follows.
        orderEntryClient.awaitExecReportWithType(trigger, 'F', TIMEOUT);

        // Stop fires — second ExecType=New on stopClOrdId, then a Fill on the
        // synthetic market order.
        assertThat(orderEntryClient.awaitExecReportWithType(stopClOrdId, '0', TIMEOUT))
                .isNew().hasClOrdId(stopClOrdId);
        Message stopFill = orderEntryClient.awaitExecReportWithType(stopClOrdId, 'F', TIMEOUT);
        assertThat(stopFill).hasClOrdId(stopClOrdId);
    }

    /// ST-048: Cancelling a resting stop-limit order before its trigger
    /// succeeds and removes the entry from the stop list.
    @Test
    void cancelStopOrderWhileRestingInStopList() {
        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Submit a stop-limit buy that will not trigger (StopPx well above last trade)
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('4')
                .quantity("100")
                .price("105")
                .stopPx(new BigDecimal("105"))
                .build());
        assertThat(orderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT)).isNew();

        // Cancel it
        String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);
        Message cancel = com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder.create()
                .origClOrdId(stopClOrdId)
                .clOrdId(cancelClOrdId)
                .symbol("AAPL")
                .side('1')
                .build();
        orderEntryClient.send(cancel);

        Message cancelReport = orderEntryClient.awaitExecReportWithType(cancelClOrdId, '4', TIMEOUT);
        assertThat(cancelReport).isCancelled();
    }
}
