/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.admin.AdminCommandRouter;
import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// System tests for trade bust and trade correction (Feature 022, AC-BC-01 / AC-BC-02).
///
/// Uses the standard `topology-a` profile. Two clients cross to generate a fill;
/// the test reads the TradeReportID (tag 571) from the fill execution report,
/// then routes a BUST_TRADE or CORRECT_TRADE admin command via `AdminCommandRouter`.
/// Both sides must receive the appropriate ExecType ('H' for bust, 'G' for correct)
/// with ExecRefID (tag 19) equal to the original fill ID.
///
/// T-0131 wave-4 migration — Artio-native; admin commands continue to
/// flow via `AdminCommandRouter` (in-process). T-0129 slice 4c2e fixed
/// the ExecType=8 reject Side and the TradeReportID(571) echo that this
/// test depends on, taking it from 0/2 → 2/2 under Artio.
class TradeBustSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Autowired
    private AdminCommandRouter adminCommandRouter;

    @Autowired
    private TradingScheduler tradingScheduler;

    /// AC-BC-01: busting a fully-filled trade produces BustCancel (ExecType='H') on both sides.
    ///
    /// Both orders were fully filled (leavesQty=0), so after bust the session-layer
    /// position is reversed: cumQty drops back to 0 and leavesQty is restored to the
    /// original order quantity.
    @Test
    @DisplayName("bust trade emits bust cancel on both sides")
    void bustTradeEmitsBustCancelOnBothSides() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        // ARTIOCLIENT1 rests buy 10@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT); // ack (ExecType='0')

        // ARTIOCLIENT2 crosses with sell 10@100 — fills both sides
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build(), sellId);

        FixView buyFill  = artioOrderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        // TradeReportID (tag 571) carries the fill ID set by ClobMatchingEngine
        String tradeReportId = stringField(buyFill, FixTags.TRADE_REPORT_ID);
        assertThat(tradeReportId)
                .as("buy fill must carry a TradeReportID")
                .isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);
        assertThat(stringField(sellFill, FixTags.TRADE_REPORT_ID))
                .as("sell fill TradeReportID must match buy fill")
                .isEqualTo(tradeReportId);

        // Route BUST_TRADE command — fill ID uses fixed-point identity (raw counter)
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(1L),
                "test-operator");

        // Both sides receive ExecType='H' (TradeCancel / BustCancel)
        FixView buyBust  = artioOrderEntryClient.awaitExecReportWithType(buyId,  'H', TIMEOUT);
        FixView sellBust = client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);

        // ExecRefID (tag 19) = original fill ID
        assertThat(stringField(buyBust, FixTags.EXEC_REF_ID))
                .as("buy bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellBust, FixTags.EXEC_REF_ID))
                .as("sell bust ExecRefID must reference the original fill")
                .isEqualTo(tradeReportId);

        // OrdStatus for a fully-filled order that was busted back to open
        assertThat(buyBust.getChar(FixTags.ORD_STATUS))
                .as("buy bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
        assertThat(sellBust.getChar(FixTags.ORD_STATUS))
                .as("sell bust OrdStatus: leavesQty restored → New (0)")
                .isEqualTo('0');
    }

    /// T-0234: a trade made by an auction uncross has a fill id like any other trade and can be
    /// busted. (Auction fills used to carry no fill id and were not in the bustable-fill index.)
    @Test
    @DisplayName("bust of an auction trade emits bust cancel on both sides")
    void bustOfAnAuctionTradeEmitsBustCancelOnBothSides() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        int aapl = 1;
        tradingScheduler.transition(aapl, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);

        String buyId = uniqueId();
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("102").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("98").build(), sellId);
        client2.awaitExecReport(sellId, TIMEOUT);

        tradingScheduler.transition(aapl, TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        FixView sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        String tradeReportId = stringField(buyFill, FixTags.TRADE_REPORT_ID);
        assertThat(tradeReportId).as("an auction fill carries a TradeReportID").isNotEmpty().isNotEqualTo("0");
        assertThat(stringField(sellFill, FixTags.TRADE_REPORT_ID)).isEqualTo(tradeReportId);

        bust(Long.parseLong(tradeReportId), 77L);

        FixView buyBust = artioOrderEntryClient.awaitExecReportWithType(buyId, 'H', TIMEOUT);
        FixView sellBust = client2.awaitExecReportWithType(sellId, 'H', TIMEOUT);
        assertThat(stringField(buyBust, FixTags.EXEC_REF_ID)).isEqualTo(tradeReportId);
        assertThat(stringField(sellBust, FixTags.EXEC_REF_ID)).isEqualTo(tradeReportId);
    }

    /// AC-BC-02: correcting a fill produces BustCorrect (ExecType='G') on both sides
    /// with the adjusted price reflected in the report.
    @Test
    @DisplayName("correct trade emits bust correct on both sides")
    void correctTradeEmitsBustCorrectOnBothSides() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId  = uniqueId();
        String sellId = uniqueId();

        // ARTIOCLIENT1 rests buy 10@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 crosses with sell 10@100
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("10").price("100").build(), sellId);

        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId,  'F', TIMEOUT);
        client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        String tradeReportId = stringField(buyFill, FixTags.TRADE_REPORT_ID);
        assertThat(tradeReportId)
                .as("buy fill must carry a TradeReportID")
                .isNotEmpty();
        long fillId = Long.parseLong(tradeReportId);

        // Correct fill price from 100 to 99, at the venue's price scale (ADR 046)
        long correctedPriceFixed = 99L * PriceScale.UNIT;
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.CORRECT_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrectedPrice(correctedPriceFixed)
                        .withCorrelationId(2L),
                "test-operator");

        // Both sides receive ExecType='G' (TradeCorrect / BustCorrect)
        FixView buyCorrect  = artioOrderEntryClient.awaitExecReportWithType(buyId,  'G', TIMEOUT);
        FixView sellCorrect = client2.awaitExecReportWithType(sellId, 'G', TIMEOUT);

        // ExecRefID (tag 19) = original fill ID
        assertThat(stringField(buyCorrect, FixTags.EXEC_REF_ID))
                .as("buy correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);
        assertThat(stringField(sellCorrect, FixTags.EXEC_REF_ID))
                .as("sell correct ExecRefID must reference the original fill ID")
                .isEqualTo(tradeReportId);

        // Corrected LastPx = 99.0
        assertThat(buyCorrect.getDouble(FixTags.LAST_PX))
                .as("buy correct LastPx must equal corrected price")
                .isEqualTo(99.0);
        assertThat(sellCorrect.getDouble(FixTags.LAST_PX))
                .as("sell correct LastPx must equal corrected price")
                .isEqualTo(99.0);
    }

    /// T-0209: fill ids are unique across instruments. Before T-0209 each instrument's engine
    /// numbered its fills from 1, so the first AAPL fill and the first MSFT fill shared an id and
    /// busting one could reach the other. Busting the MSFT fill must bust only the MSFT orders,
    /// and the AAPL fill must still be bustable afterwards.
    @Test
    @DisplayName("bust on the second instrument leaves the first instruments fill intact")
    void bustOnTheSecondInstrumentLeavesTheFirstInstrumentsFillIntact() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String[] aapl = cross(client2, "AAPL");
        String[] msft = cross(client2, "MSFT");
        String aaplFill = aapl[2];
        String msftFill = msft[2];
        assertThat(msftFill).as("fill ids of different instruments").isNotEqualTo(aaplFill);

        bust(Long.parseLong(msftFill), 3L);
        assertThat(stringField(artioOrderEntryClient.awaitExecReportWithType(msft[0], 'H', TIMEOUT),
                FixTags.EXEC_REF_ID)).isEqualTo(msftFill);
        client2.awaitExecReportWithType(msft[1], 'H', TIMEOUT);

        bust(Long.parseLong(aaplFill), 4L);
        assertThat(stringField(artioOrderEntryClient.awaitExecReportWithType(aapl[0], 'H', TIMEOUT),
                FixTags.EXEC_REF_ID)).isEqualTo(aaplFill);
        client2.awaitExecReportWithType(aapl[1], 'H', TIMEOUT);
        assertThat(artioOrderEntryClient.capturedMessages()).as("each order busted exactly once")
                .filteredOn(m -> "8".equals(m.msgType()) && m.isSetField(FixTags.EXEC_TYPE)
                        && m.getChar(FixTags.EXEC_TYPE) == 'H'
                        && java.util.Set.of(aapl[0], msft[0]).contains(stringField(m, FixTags.CL_ORD_ID)))
                .extracting(m -> stringField(m, FixTags.EXEC_REF_ID))
                .containsExactlyInAnyOrder(msftFill, aaplFill);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /// Crosses 10@100 on `symbol`: ARTIOCLIENT1 buys, `seller` sells.
    ///
    /// @return the buy ClOrdID, the sell ClOrdID and the fill's TradeReportID
    private String[] cross(final ArtioFixTestClient seller, final String symbol) {
        String buyId = uniqueId();
        String sellId = uniqueId();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol(symbol).side('1').orderType('2')
                .quantity("10").price("100").build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        seller.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol(symbol).side('2').orderType('2')
                .quantity("10").price("100").build(), sellId);
        FixView buyFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        seller.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        String tradeReportId = stringField(buyFill, FixTags.TRADE_REPORT_ID);
        assertThat(tradeReportId).as("%s fill must carry a TradeReportID", symbol).isNotEmpty();
        return new String[] {buyId, sellId, tradeReportId};
    }

    private void bust(final long fillId, final long correlationId) {
        adminCommandRouter.route(
                new SimpleAdminCommand()
                        .withCommandType(AdminCommandType.BUST_TRADE.wireValue())
                        .withFillId(fillId)
                        .withCorrelationId(correlationId),
                "test-operator");
    }

    private static String uniqueId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static String stringField(final FixView view, final int tag) {
        return view.isSetField(tag) ? view.getString(tag) : "";
    }
}
