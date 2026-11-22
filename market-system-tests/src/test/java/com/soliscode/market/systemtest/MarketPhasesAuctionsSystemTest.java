/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for Feature 016: auction-aware order queuing.
///
/// T-0131 — fully migrated to Artio. Both the OE path (`artioOrderEntryClient`)
/// and the MD subscription path (`artioMarketDataClient` with
/// `subscribeIncremental` + `awaitSnapshot` + `awaitIncremental` returning
/// `FixView`) live on the base [IncrementalTopologyASystemTest] shared
/// clients.
class MarketPhasesAuctionsSystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL = 1;

    @Autowired
    private TradingScheduler scheduler;

    /// Orders submitted during the COLLECTING sub-phase must not fill
    /// immediately. Both sides receive New (ExecType='0') acknowledgements;
    /// no fill reports are emitted until UNCROSSING fires.
    @Test
    @DisplayName("auction collection holds orders no immediate fill")
    void auctionCollectionHoldsOrdersNoImmediateFill() {
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        FixView buyAck = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(buyAck.getChar(FixTags.EXEC_TYPE))
                .as("buy should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        FixView sellAck = artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);
        assertThat(sellAck.getChar(FixTags.EXEC_TYPE))
                .as("sell should be acknowledged (not filled) during COLLECTING")
                .isEqualTo('0');

        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill.getChar(FixTags.EXEC_TYPE))
                .as("buyer should fill after uncrossing")
                .isEqualTo('F');

        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill.getChar(FixTags.EXEC_TYPE))
                .as("seller should fill after uncrossing")
                .isEqualTo('F');
    }

    /// T-0213 (F-016 Rule PH-13, F-001 Rule 10): an auction call accepts orders that cross.
    /// A bid at 105 and an ask at 100 are both acknowledged, rest unmatched, and trade at one
    /// price when the auction uncrosses. Before T-0213 the ask tripped the crossed-book check
    /// on the matching thread and was never answered.
    @Test
    @DisplayName("auction collection accepts orders that cross and uncrosses them")
    void auctionCollectionAcceptsOrdersThatCrossAndUncrossesThem() {
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("105").build(), buyId);
        assertThat(artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .isEqualTo('0');

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        assertThat(artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT).getChar(FixTags.EXEC_TYPE))
                .as("a sell priced through the bid is acknowledged during COLLECTING")
                .isEqualTo('0');

        scheduler.triggerOpeningAuctionUncrossing(AAPL);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(buyFill.getString(FixTags.LAST_PX))
                .as("both sides trade at the one auction price")
                .isEqualTo(sellFill.getString(FixTags.LAST_PX));
    }

    /// T-0229: an auction fill is reported with the order's true quantities. A buy for 100 that
    /// trades 40 in the uncross is partly filled with 60 open, and those 60 can then be
    /// cancelled; the sell that traded in full is done, and a cancel of it is rejected. (Every
    /// auction fill used to be reported as a complete fill, and the matching engine kept a
    /// filled order open.)
    @Test
    @DisplayName("auction fill reports open and cumulative quantity and the remainder can be cancelled")
    void auctionFillReportsOpenAndCumulativeQuantityAndTheRemainderCanBeCancelled() {
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("105").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("40").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        scheduler.triggerOpeningAuctionUncrossing(AAPL);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill.getChar(FixTags.ORD_STATUS)).as("buy: partially filled").isEqualTo('1');
        assertThat(new BigDecimal(buyFill.getString(FixTags.LAST_QTY))).isEqualByComparingTo("40");
        assertThat(new BigDecimal(buyFill.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("60");
        assertThat(new BigDecimal(buyFill.getString(FixTags.CUM_QTY))).isEqualByComparingTo("40");
        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill.getChar(FixTags.ORD_STATUS)).as("sell: filled").isEqualTo('2');
        assertThat(new BigDecimal(sellFill.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        assertThat(new BigDecimal(sellFill.getString(FixTags.CUM_QTY))).isEqualByComparingTo("40");

        String cancelBuy = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelBuy).origClOrdId(buyId).symbol("AAPL").side('1').build(), cancelBuy);
        FixView cancelled = artioOrderEntryClient.awaitExecReport(cancelBuy, TIMEOUT);
        assertThat(cancelled.getChar(FixTags.ORD_STATUS)).as("the remainder is cancelled").isEqualTo('4');
        assertThat(new BigDecimal(cancelled.getString(FixTags.LEAVES_QTY))).isEqualByComparingTo("0");
        assertThat(new BigDecimal(cancelled.getString(FixTags.CUM_QTY))).isEqualByComparingTo("40");

        String cancelSell = uniqueId();
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .clOrdId(cancelSell).origClOrdId(sellId).symbol("AAPL").side('2').build(), cancelSell);
        assertThat(artioOrderEntryClient.awaitOrderCancelReject(cancelSell, TIMEOUT))
                .as("a cancel of the filled order is rejected").isNotNull();
    }

    /// AC-IMD-18: after auction uncrossing, the market-data layer must emit a
    /// `35=X` book update reflecting the post-auction state.
    @Test
    @DisplayName("auction uncrossing emits market data update after fills AC IMD 18")
    void auctionUncrossingEmitsMarketDataUpdateAfterFillsAcImd18() throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");
        FixView baseline = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(baseline.msgType())
                .as("initial subscription delivers 35=W baseline")
                .isEqualTo("W");

        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(100);

        String buyId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build(), sellId);
        artioOrderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // T-0131 — `drainAndClear` on the Artio MD client also unsubscribes
        // (see ArtioMarketDataTestClient javadoc); drain pre-uncrossing
        // noise THEN re-subscribe so the post-uncrossing 35=X reaches us.
        artioMarketDataClient.drainAndClear(Duration.ofMillis(300));
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT); // drain re-subscribe baseline

        scheduler.triggerOpeningAuctionUncrossing(AAPL);
        pause(200);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill.getChar(FixTags.EXEC_TYPE))
                .as("buyer fills at uncrossing")
                .isEqualTo('F');
        FixView sellFill = artioOrderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill.getChar(FixTags.EXEC_TYPE))
                .as("seller fills at uncrossing")
                .isEqualTo('F');

        FixView mdUpdate = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(mdUpdate).as("35=X market-data delta emitted after auction fills").isNotNull();
        assertThat(mdUpdate.msgType())
                .as("post-auction market-data message is 35=X")
                .isEqualTo("X");
    }

    /// Market orders submitted during PRE_OPEN must be rejected.
    @Test
    @DisplayName("non matching phase rejects market order")
    void nonMatchingPhaseRejectsMarketOrder() {
        scheduler.triggerPreOpen(AAPL);
        pause(100);

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('1') // '1'=MARKET
                .quantity("50").build(), orderId);
        FixView response = artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertThat(response.getChar(FixTags.EXEC_TYPE))
                .as("market order rejected during PRE_OPEN")
                .isEqualTo('8');
    }

    /// IOC orders submitted during auction COLLECTING must be rejected.
    @Test
    @DisplayName("auction collection rejects ioc order")
    void auctionCollectionRejectsIocOrder() {
        scheduler.triggerOpeningAuctionCollecting(AAPL);
        pause(500);

        String orderId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2').timeInForce('3')
                .quantity("50").price("100").build(), orderId);
        FixView response = artioOrderEntryClient.awaitExecReport(orderId, Duration.ofSeconds(10));
        assertThat(response.getChar(FixTags.EXEC_TYPE))
                .as("IOC order rejected during auction COLLECTING")
                .isEqualTo('8');
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static void pause(final long ms) {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            LockSupport.parkNanos(1_000_000L);
        }
    }
}
