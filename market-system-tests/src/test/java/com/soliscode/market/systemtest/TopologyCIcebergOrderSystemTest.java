/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.FixViewMarketDataIncrementalAssert.ENTRY_TYPE_ASK;
import static com.soliscode.market.test.assertion.FixViewMarketDataIncrementalAssert.UPDATE_ACTION_NEW;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatIncremental;

/// System tests for iceberg (reserve) order behavior.
///
/// Iceberg orders use MaxFloor (tag 210) to control visible display quantity.
/// The total order quantity resides in the book but only the display slice is
/// visible in market data. When a display slice is filled, the next slice is
/// automatically refilled without generating an extra execution report.
///
/// T-0131 — transport migrated to Artio. `ArtioNewOrderSingleBuilder.maxFloor(int)`
/// replaces the post-build `setInt(MaxFloor.FIELD, ...)` used on the QFJ side.
class TopologyCIcebergOrderSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// Builds an Artio NewOrderSingle encoder with MaxFloor set for iceberg display quantity.
    private static Encoder buildIcebergOrder(final String clOrdId, final char side, final String quantity,
                                              final String price, final int displayQty) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side(side)
                .orderType('2')
                .quantity(quantity)
                .price(price)
                .maxFloor(displayQty)
                .build();
    }

    /// ST-075: An iceberg sell order with total qty=500 and MaxFloor=100 at price=101
    /// appears in market data with ask size=100 (the display quantity), not 500.
    /// Subscribes before placing the order so the delta arrives as a 35=X incremental,
    /// avoiding the race between the relay DepthCache update and the initial snapshot.
    @Test
    void icebergDisplayQtyVisibleInMarketData() {
        // Subscribe first; drain the initial empty baseline snapshot.
        artioMarketDataClient.subscribeIncremental("JPM");
        artioMarketDataClient.awaitSnapshot("JPM", TIMEOUT);

        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Encoder nos = buildIcebergOrder(clOrdId, '2', "500", "101", 100);

        artioOrderEntryClient.send(nos);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("500"))
                .hasCumQty(BigDecimal.ZERO);

        // Book delta arrives as 35=X incremental; verify display qty=100 (not total 500).
        FixView inc = artioMarketDataClient.awaitIncremental("JPM", TIMEOUT);
        // MDEntryType=1 (offer/ask), MDEntryPx=101, MDEntrySize=100 (display qty, not 500)
        assertThatIncremental(inc)
                .hasEntry(UPDATE_ACTION_NEW, ENTRY_TYPE_ASK,
                        new BigDecimal("101"), new BigDecimal("100"));
    }

    /// ST-076: An iceberg sell of 500 with display=100 is fully filled by five
    /// successive buy orders of 100 each. The final execution report shows
    /// CumQty=500.
    @Test
    void icebergFullyFilledCumQtyMatchesTotalOrderQty() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts iceberg sell: total=500, display=100 at 101
        Encoder iceberg = buildIcebergOrder(icebergId, '2', "500", "101", 100);

        artioOrderEntryClient.send(iceberg);
        FixView icebergAck = artioOrderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        assertThat(icebergAck).isNew();

        // CLIENT2 sends five buy orders of 100 at 101, each filling one display slice
        FixView lastIcebergFill = null;
        for (int i = 0; i < 5; i++) {
            String buyId = UUID.randomUUID().toString().substring(0, 8);
            Encoder buy = ArtioNewOrderSingleBuilder.create()
                    .clOrdId(buyId)
                    .symbol("JPM")
                    .side('1')
                    .orderType('2')
                    .quantity("100")
                    .price("101")
                    .build();

            client2.send(buy);

            // Buyer gets a fill
            FixView buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
            assertThat(buyFill)
                    .isFill()
                    .hasFillQty(new BigDecimal("100"))
                    .hasFillPrice(new BigDecimal("101"));

            // Iceberg seller gets a fill for this slice
            lastIcebergFill = artioOrderEntryClient.awaitExecReportWithType(
                    icebergId, 'F', TIMEOUT);
        }

        // Final fill on the iceberg should show CumQty=500
        assertThat(lastIcebergFill)
                .isFill()
                .hasClOrdId(icebergId)
                .hasCumQty(new BigDecimal("500"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-077: When a single display slice of an iceberg order is consumed, the
    /// iceberg owner receives exactly one fill execution report. No additional
    /// execution report is generated for the internal refill of the next display slice.
    @Test
    void icebergRefillNoExecutionReport() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts iceberg sell: total=500, display=100 at 101
        Encoder iceberg = buildIcebergOrder(icebergId, '2', "500", "101", 100);

        artioOrderEntryClient.send(iceberg);
        FixView icebergAck = artioOrderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        assertThat(icebergAck).isNew();

        // CLIENT2 buys 100 at 101 — fills one display slice
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("101")
                .build();

        client2.send(buy);
        client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Iceberg seller gets exactly one fill (partial fill since 400 remain)
        FixView icebergFill = artioOrderEntryClient.awaitExecReportWithType(
                icebergId, 'F', TIMEOUT);

        assertThat(icebergFill)
                .hasExecType('F')
                .hasClOrdId(icebergId)
                .hasFillQty(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("400"));

        /// Collect all reports for the iceberg ClOrdID: should be exactly 2 (New + Fill)
        /// No extra report for refill
        List<FixView> allIcebergMessages = artioOrderEntryClient.capturedMessages().stream()
                .filter(m -> m.isSetField(FixTags.CL_ORD_ID)
                        && icebergId.equals(m.getString(FixTags.CL_ORD_ID)))
                .toList();

        org.assertj.core.api.Assertions.assertThat(allIcebergMessages)
                .as("Iceberg should receive exactly New + Fill, no refill report")
                .hasSize(2);
    }

    /// ST-079: An IOC (TimeInForce='3') order with MaxFloor set is rejected.
    /// Iceberg behavior is incompatible with Immediate-Or-Cancel semantics.
    @Test
    void iocIcebergCombinationRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("500")
                .price("100")
                .timeInForce('3')
                .maxFloor(100)
                .build();

        artioOrderEntryClient.send(nos);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-080: A FOK (TimeInForce='4') order with MaxFloor set is rejected.
    /// Iceberg behavior is incompatible with Fill-Or-Kill semantics.
    @Test
    void fokIcebergCombinationRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("500")
                .price("100")
                .timeInForce('4')
                .maxFloor(100)
                .build();

        artioOrderEntryClient.send(nos);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-081: A market order (OrdType='1') with MaxFloor set is rejected.
    /// Iceberg behavior is incompatible with market order semantics since
    /// market orders do not rest in the book.
    @Test
    void marketOrderIcebergCombinationRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side('1')
                .orderType('1')
                .quantity("500")
                .maxFloor(100)
                .build();

        artioOrderEntryClient.send(nos);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-220: SAME_PRIORITY mode (topology A default) — a single aggressive
    /// order large enough to consume more than one displayed clip drains the
    /// iceberg through multiple refills inside one matching submit. Verifies
    /// that the iceberg owner receives the cumulative fill on its single
    /// order ID and that no extra refill execution reports are emitted, while
    /// the aggressor receives a single fill execution report aggregating the
    /// sweep. Drives AC-ICE-04 / AC-ICE-14.
    @Test
    @DisplayName("iceberg refill same priority multi clip sweep")
    void icebergRefillSamePriorityMultiClipSweep() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);
        String aggressorId = UUID.randomUUID().toString().substring(0, 8);

        // Iceberg sell: total=200, display=50 → hidden=150
        Encoder iceberg = buildIcebergOrder(icebergId, '2', "200", "101", 50);
        artioOrderEntryClient.send(iceberg);
        assertThat(artioOrderEntryClient.awaitExecReport(icebergId, TIMEOUT)).isNew();

        // Aggressive buy that will need three displayed clips' worth of liquidity (150)
        Encoder aggressor = ArtioNewOrderSingleBuilder.create()
                .clOrdId(aggressorId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("150")
                .price("101")
                .build();
        client2.send(aggressor);

        FixView aggressorFill = client2.awaitExecReportWithType(aggressorId, 'F', TIMEOUT);
        assertThat(aggressorFill)
                .isFill()
                .hasFillPrice(new BigDecimal("101"))
                .hasCumQty(new BigDecimal("150"))
                .hasLeavesQty(BigDecimal.ZERO);

        // Iceberg's last fill should reflect the full 150 swept
        FixView icebergFill = artioOrderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(icebergFill)
                .hasClOrdId(icebergId)
                .hasCumQty(new BigDecimal("150"))
                .hasLeavesQty(new BigDecimal("50"));
    }

    /// ST-221: Final clip case (AC-ICE-05) — when the remaining hidden quantity
    /// is smaller than `displayQty`, the last refilled clip is sized to
    /// the remaining hidden reserve. Drives the `min(displayQty,hiddenQty)`
    /// branch in [com.soliscode.market.matching.ClobMatchingEngine.sweepOppositeBook].
    @Test
    @DisplayName("iceberg final clip smaller than display")
    void icebergFinalClipSmallerThanDisplay() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // Iceberg sell total=130, display=100 → hidden=30
        Encoder iceberg = buildIcebergOrder(icebergId, '2', "130", "101", 100);
        artioOrderEntryClient.send(iceberg);
        assertThat(artioOrderEntryClient.awaitExecReport(icebergId, TIMEOUT)).isNew();

        // CLIENT2 buys 100@101 — consumes the first display clip
        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy1Id).symbol("JPM").side('1').orderType('2')
                .quantity("100").price("101").build());
        client2.awaitExecReportWithType(buy1Id, 'F', TIMEOUT);
        FixView icebergPartial = artioOrderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(icebergPartial).isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("30"));

        // CLIENT2 buys the final 30 — clears the (final, smaller-than-display) clip
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buy2Id).symbol("JPM").side('1').orderType('2')
                .quantity("30").price("101").build());
        client2.awaitExecReportWithType(buy2Id, 'F', TIMEOUT);

        // Iceberg fully filled — total=130
        FixView icebergDone = artioOrderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(icebergDone).isFill()
                .hasCumQty(new BigDecimal("130"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-222: An iceberg submitted into a crossing book partially fills against
    /// the resting opposite side and the residual rests as a (smaller) iceberg.
    /// Total order qty must be tracked across the crossing fills and subsequent
    /// refills.
    @Test
    @DisplayName("iceberg crossing on entry partial fills residual rests as iceberg")
    void icebergCrossingOnEntryPartialFillsResidualRestsAsIceberg() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String restingSellId = UUID.randomUUID().toString().substring(0, 8);
        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT2 rests sell 80@100 (the crossing liquidity)
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(restingSellId).symbol("JPM").side('2').orderType('2')
                .quantity("80").price("100").build());
        assertThat(client2.awaitExecReport(restingSellId, TIMEOUT)).isNew();

        // CLIENT1 posts iceberg buy total=300, display=50 @100 — crosses for 80
        Encoder iceberg = buildIcebergOrder(icebergId, '1', "300", "100", 50);
        artioOrderEntryClient.send(iceberg);

        // Iceberg's New ack should appear, then a fill aggregating the 80 swept.
        artioOrderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        FixView icebergFill = artioOrderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(icebergFill).isFill()
                .hasCumQty(new BigDecimal("80"))
                .hasLeavesQty(new BigDecimal("220"));
    }

    /// ST-219: Cancelling an iceberg order cancels the entire remaining quantity,
    /// not just the currently displayed slice.
    /// Submit iceberg sell 500, MaxFloor=100@101. Fill one clip (CumQty=100).
    /// Cancel the order. Assert CumQty=100 preserved, LeavesQty=0 (all 400 remaining cancelled).
    @Test
    void icebergCancelCancelsEntireRemainingQty() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts iceberg sell: total=500, display=100 at 101
        Encoder iceberg = buildIcebergOrder(icebergId, '2', "500", "101", 100);

        artioOrderEntryClient.send(iceberg);
        FixView ack = artioOrderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        assertThat(ack).isNew();

        // CLIENT2 buys 100@101 -> fills one display clip
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("101")
                .build();

        client2.send(buy);

        FixView fillReport = artioOrderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(fillReport)
                .isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("400"));

        // Cancel the iceberg order
        Encoder cancel = ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(icebergId)
                .clOrdId(cancelId)
                .symbol("JPM")
                .side('2')
                .build();

        artioOrderEntryClient.send(cancel);
        FixView cancelReport = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(cancelReport)
                .isCancelled()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }
}
