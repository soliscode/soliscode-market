/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System tests for stop order behavior.
///
/// Covers stop-limit order acceptance (held in stop list, not visible in book)
/// and stop order triggering when the last trade price crosses the stop price.
///
/// T-0131 wave-5 migration — Artio-native; MD-client wave migrated the
/// snapshot path onto `artioMarketDataClient`.
class StopOrderSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
        artioMarketDataClient.clearCaptured();
    }

    /// ST-045: A stop-limit buy order is accepted with ExecType=New but does not
    /// appear in the order book. Market data should show no bid level for the
    /// stop order since it resides in the stop list until triggered.
    @Test
    void stopOrderAcceptedNotInBook() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Subscribe to market data for AAPL
        artioMarketDataClient.subscribe("AAPL");

        // Submit a stop-limit buy: OrdType='4' (StopLimit), StopPx=101, Price=101
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('4')
                .quantity("100")
                .price("101")
                .stopPx(new BigDecimal("101"))
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // Stop-limit order is accepted
        assertThat(report)
                .isNew()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);

        // Place a visible sell order to produce a snapshot with an ask level
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("105")
                .build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Await a snapshot that has the sell but no bid (stop order should not be in book)
        FixView snapshot = artioMarketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);

        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(0)
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("50"));
    }

    /// ST-044: A stop buy order triggers when the last trade price crosses the
    /// stop price. The stop order receives a second ExecType=New report when it
    /// is promoted from the stop list into the order book.
    @Test
    void stopOrderTwoNewReportsOnTrigger() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Step 1: ARTIOCLIENT1 submits stop-limit buy: StopPx=101, Price=102
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('4')
                .quantity("100")
                .price("102")
                .stopPx(new BigDecimal("101"))
                .build(), stopClOrdId);
        FixView stopAck = artioOrderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT);
        assertThat(stopAck)
                .isNew()
                .hasClOrdId(stopClOrdId);

        // Step 2: ARTIOCLIENT2 posts a sell at 100 (resting)
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build(), sell1Id);
        client2.awaitExecReport(sell1Id, TIMEOUT);

        // Step 3: ARTIOCLIENT1 buys at 100 — trades at 100 (last price = 100, below stop)
        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build(), buy1Id);
        FixView buy1Fill = artioOrderEntryClient.awaitExecReportWithType(buy1Id, 'F', TIMEOUT);
        assertThat(buy1Fill).isFill();

        // Step 4: ARTIOCLIENT2 posts a sell at 101 (resting)
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build(), sell2Id);
        client2.awaitExecReport(sell2Id, TIMEOUT);

        // Step 5: ARTIOCLIENT1 buys at 101 — trades at 101 (last price = 101, triggers stop)
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build(), buy2Id);
        FixView buy2Fill = artioOrderEntryClient.awaitExecReportWithType(buy2Id, 'F', TIMEOUT);
        assertThat(buy2Fill).isFill();

        // Step 6: Stop order triggered — second ExecType=New arrives for the stop ClOrdID
        FixView triggerReport = artioOrderEntryClient.awaitExecReportWithType(
                stopClOrdId, '0', TIMEOUT);

        assertThat(triggerReport)
                .isNew()
                .hasClOrdId(stopClOrdId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-046: A sell stop-limit triggers when the last trade price falls
    /// through StopPx.
    @Test
    void sellStopTriggersOnPriceFall() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Step 1: ARTIOCLIENT1 submits sell stop-limit at StopPx=99, Price=98
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('2')
                .orderType('4')
                .quantity("100")
                .price("98")
                .stopPx(new BigDecimal("99"))
                .build(), stopClOrdId);
        assertThat(artioOrderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT)).isNew();

        /// Step 2: Set the last trade price to 100, then to 99 (triggering)
        /// by running ARTIOCLIENT2 buy → ARTIOCLIENT1 sell at decreasing prices.
        String resting1 = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(resting1)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build(), resting1);
        client2.awaitExecReport(resting1, TIMEOUT);

        String firstHit = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(firstHit)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("100")
                .build(), firstHit);
        assertThat(artioOrderEntryClient.awaitExecReportWithType(firstHit, 'F', TIMEOUT))
                .hasFillPrice(new BigDecimal("100"));

        // ARTIOCLIENT2 buys at 99 (resting); ARTIOCLIENT1 sells at 99 → trades at 99
        String resting2 = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(resting2)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("99")
                .build(), resting2);
        client2.awaitExecReport(resting2, TIMEOUT);

        String triggerHit = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(triggerHit)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("99")
                .build(), triggerHit);
        assertThat(artioOrderEntryClient.awaitExecReportWithType(triggerHit, 'F', TIMEOUT))
                .hasFillPrice(new BigDecimal("99"));

        /// Step 3: Sell stop triggered — second ExecType=New on the stop ClOrdID.
        FixView triggerReport = artioOrderEntryClient.awaitExecReportWithType(
                stopClOrdId, '0', TIMEOUT);
        assertThat(triggerReport)
                .isNew()
                .hasClOrdId(stopClOrdId)
                .hasLeavesQty(new BigDecimal("100"));
    }

    /// ST-047: A stop-market buy order (OrdType=Stop, no Price) triggers and
    /// executes at the next available ask. Verifies the STOP → MARKET
    /// promotion path in `InstrumentProcessor.processTriggers`.
    @Test
    void stopMarketOrderTriggersAndExecutesImmediately() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Stop-market buy at StopPx=101 (no Price field)
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('3') // FIX OrdType=3 (Stop / Stop Loss)
                .quantity("100")
                .stopPx(new BigDecimal("101"))
                .build(), stopClOrdId);
        assertThat(artioOrderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT)).isNew();

        // Resting ask at 102 — will be the trigger target after the stop fires
        String ask102Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(ask102Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("102")
                .build(), ask102Id);
        client2.awaitExecReport(ask102Id, TIMEOUT);

        // Drive the last trade price up to 101 to trigger the stop
        String resting = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(resting)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build(), resting);
        client2.awaitExecReport(resting, TIMEOUT);

        String trigger = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(trigger)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("10")
                .price("101")
                .build(), trigger);
        // Trigger trade consumes the resting ask — we don't assert its exact
        // price here; the focus of this test is the stop-market promotion.
        artioOrderEntryClient.awaitExecReportWithType(trigger, 'F', TIMEOUT);

        // Stop fires — second ExecType=New on stopClOrdId, then a Fill on the
        // synthetic market order.
        assertThat(artioOrderEntryClient.awaitExecReportWithType(stopClOrdId, '0', TIMEOUT))
                .isNew().hasClOrdId(stopClOrdId);
        FixView stopFill = artioOrderEntryClient.awaitExecReportWithType(stopClOrdId, 'F', TIMEOUT);
        assertThat(stopFill).hasClOrdId(stopClOrdId);
    }

    /// ST-048: Cancelling a resting stop-limit order before its trigger
    /// succeeds and removes the entry from the stop list.
    @Test
    void cancelStopOrderWhileRestingInStopList() {
        String stopClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Submit a stop-limit buy that will not trigger (StopPx well above last trade)
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(stopClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('4')
                .quantity("100")
                .price("105")
                .stopPx(new BigDecimal("105"))
                .build(), stopClOrdId);
        assertThat(artioOrderEntryClient.awaitExecReport(stopClOrdId, TIMEOUT)).isNew();

        // Cancel it
        String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(stopClOrdId)
                .clOrdId(cancelClOrdId)
                .symbol("AAPL")
                .side('1')
                .build(), cancelClOrdId);

        FixView cancelReport = artioOrderEntryClient.awaitExecReportWithType(cancelClOrdId, '4', TIMEOUT);
        assertThat(cancelReport).isCancelled();
    }
}
