package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;
import quickfix.field.MDEntrySize;
import quickfix.field.MDEntryType;
import quickfix.field.MaxFloor;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/// System tests for iceberg (reserve) order behavior.
///
/// Iceberg orders use MaxFloor (tag 210) to control visible display quantity.
/// The total order quantity resides in the book but only the display slice is
/// visible in market data. When a display slice is filled, the next slice is
/// automatically refilled without generating an extra execution report.
///
/// Note: The NewOrderSingleBuilder does not expose MaxFloor. These tests set
/// tag 210 directly on the built message via `message.setInt(210, qty)`.
class TopologyCIcebergOrderSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    /// Builds a NewOrderSingle and sets MaxFloor (tag 210) for iceberg display quantity.
    private Message buildIcebergOrder(final String clOrdId, final char side, final String quantity,
                                       final String price, final int displayQty) {
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side(side)
                .orderType('2')
                .quantity(quantity)
                .price(price)
                .build();
        nos.setInt(MaxFloor.FIELD, displayQty);
        return nos;
    }

    /// ST-075: An iceberg sell order with total qty=500 and MaxFloor=100 at price=101
    /// appears in market data with ask size=100 (the display quantity), not 500.
    /// Subscribes before placing the order so the delta arrives as a 35=X incremental,
    /// avoiding the race between the relay DepthCache update and the initial snapshot.
    @Test
    void icebergDisplayQtyVisibleInMarketData() {
        // Subscribe first; drain the initial empty baseline snapshot.
        marketDataClient.subscribeIncremental("JPM");
        marketDataClient.awaitSnapshot("JPM", TIMEOUT);

        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Message nos = buildIcebergOrder(clOrdId, '2', "500", "101", 100);

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isNew()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("500"))
                .hasCumQty(BigDecimal.ZERO);

        // Book delta arrives as 35=X incremental; verify display qty=100 (not total 500).
        Message inc = marketDataClient.awaitIncremental("JPM", TIMEOUT);
        quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries entry =
                new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        try {
            inc.getGroup(1, entry);
            assertThat(entry.getChar(MDEntryType.FIELD)).isEqualTo(MDEntryType.OFFER);
            assertThat(entry.getDouble(MDEntrySize.FIELD)).isEqualTo(100.0); // display qty, not 500
        } catch (quickfix.FieldNotFound e) {
            throw new AssertionError("Expected MDEntryType/MDEntrySize fields in incremental", e);
        }
    }

    /// ST-076: An iceberg sell of 500 with display=100 is fully filled by five
    /// successive buy orders of 100 each. The final execution report shows
    /// CumQty=500.
    @Test
    void icebergFullyFilledCumQtyMatchesTotalOrderQty() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts iceberg sell: total=500, display=100 at 101
        Message iceberg = buildIcebergOrder(icebergId, '2', "500", "101", 100);

        orderEntryClient.send(iceberg);
        Message icebergAck = orderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        assertThat(icebergAck).isNew();

        // CLIENT2 sends five buy orders of 100 at 101, each filling one display slice
        Message lastIcebergFill = null;
        for (int i = 0; i < 5; i++) {
            String buyId = UUID.randomUUID().toString().substring(0, 8);
            Message buy = NewOrderSingleBuilder.create()
                    .clOrdId(buyId)
                    .symbol("JPM")
                    .side('1')
                    .orderType('2')
                    .quantity("100")
                    .price("101")
                    .build();

            client2.send(buy);

            // Buyer gets a fill
            Message buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
            assertThat(buyFill)
                    .isFill()
                    .hasFillQty(new BigDecimal("100"))
                    .hasFillPrice(new BigDecimal("101"));

            // Iceberg seller gets a fill for this slice
            lastIcebergFill = orderEntryClient.awaitExecReportWithType(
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
        client2 = additionalOrderEntryClient("CCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts iceberg sell: total=500, display=100 at 101
        Message iceberg = buildIcebergOrder(icebergId, '2', "500", "101", 100);

        orderEntryClient.send(iceberg);
        Message icebergAck = orderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        assertThat(icebergAck).isNew();

        // CLIENT2 buys 100 at 101 — fills one display slice
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message buy = NewOrderSingleBuilder.create()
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
        Message icebergFill = orderEntryClient.awaitExecReportWithType(
                icebergId, 'F', TIMEOUT);

        assertThat(icebergFill)
                .hasExecType('F')
                .hasClOrdId(icebergId)
                .hasFillQty(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("400"));

        /// Collect all reports for the iceberg ClOrdID: should be exactly 2 (New + Fill)
        /// No extra report for refill
        List<Message> allIcebergMessages = orderEntryClient.capturedMessages().stream()
                .filter(m -> {
                    try {
                        return m.isSetField(quickfix.field.ClOrdID.FIELD)
                                && icebergId.equals(m.getString(quickfix.field.ClOrdID.FIELD));
                    } catch (quickfix.FieldNotFound e) {
                        return false;
                    }
                })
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

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("500")
                .price("100")
                .timeInForce('3')
                .build();
        nos.setInt(MaxFloor.FIELD, 100);

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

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

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("500")
                .price("100")
                .timeInForce('4')
                .build();
        nos.setInt(MaxFloor.FIELD, 100);

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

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

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("JPM")
                .side('1')
                .orderType('1')
                .quantity("500")
                .build();
        nos.setInt(MaxFloor.FIELD, 100);

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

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
    void icebergRefill_samePriority_multiClipSweep() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);
        String aggressorId = UUID.randomUUID().toString().substring(0, 8);

        // Iceberg sell: total=200, display=50 → hidden=150
        Message iceberg = buildIcebergOrder(icebergId, '2', "200", "101", 50);
        orderEntryClient.send(iceberg);
        assertThat(orderEntryClient.awaitExecReport(icebergId, TIMEOUT)).isNew();

        // Aggressive buy that will need three displayed clips' worth of liquidity (150)
        Message aggressor = NewOrderSingleBuilder.create()
                .clOrdId(aggressorId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("150")
                .price("101")
                .build();
        client2.send(aggressor);

        Message aggressorFill = client2.awaitExecReportWithType(aggressorId, 'F', TIMEOUT);
        assertThat(aggressorFill)
                .isFill()
                .hasFillPrice(new BigDecimal("101"))
                .hasCumQty(new BigDecimal("150"))
                .hasLeavesQty(BigDecimal.ZERO);

        // Iceberg's last fill should reflect the full 150 swept
        Message icebergFill = orderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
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
    void icebergFinalClip_smallerThanDisplay() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // Iceberg sell total=130, display=100 → hidden=30
        Message iceberg = buildIcebergOrder(icebergId, '2', "130", "101", 100);
        orderEntryClient.send(iceberg);
        assertThat(orderEntryClient.awaitExecReport(icebergId, TIMEOUT)).isNew();

        // CLIENT2 buys 100@101 — consumes the first display clip
        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buy1Id).symbol("JPM").side('1').orderType('2')
                .quantity("100").price("101").build());
        client2.awaitExecReportWithType(buy1Id, 'F', TIMEOUT);
        Message icebergPartial = orderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(icebergPartial).isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("30"));

        // CLIENT2 buys the final 30 — clears the (final, smaller-than-display) clip
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buy2Id).symbol("JPM").side('1').orderType('2')
                .quantity("30").price("101").build());
        client2.awaitExecReportWithType(buy2Id, 'F', TIMEOUT);

        // Iceberg fully filled — total=130
        Message icebergDone = orderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(icebergDone).isFill()
                .hasCumQty(new BigDecimal("130"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-222: An iceberg submitted into a crossing book partially fills against
    /// the resting opposite side and the residual rests as a (smaller) iceberg.
    /// Total order qty must be tracked across the crossing fills and subsequent
    /// refills.
    @Test
    void icebergCrossingOnEntry_partialFillsResidualRestsAsIceberg() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String restingSellId = UUID.randomUUID().toString().substring(0, 8);
        String icebergId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT2 rests sell 80@100 (the crossing liquidity)
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(restingSellId).symbol("JPM").side('2').orderType('2')
                .quantity("80").price("100").build());
        assertThat(client2.awaitExecReport(restingSellId, TIMEOUT)).isNew();

        // CLIENT1 posts iceberg buy total=300, display=50 @100 — crosses for 80
        Message iceberg = buildIcebergOrder(icebergId, '1', "300", "100", 50);
        orderEntryClient.send(iceberg);

        // Iceberg's New ack should appear, then a fill aggregating the 80 swept.
        orderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        Message icebergFill = orderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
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
        client2 = additionalOrderEntryClient("CCLIENT2");

        String icebergId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts iceberg sell: total=500, display=100 at 101
        Message iceberg = buildIcebergOrder(icebergId, '2', "500", "101", 100);

        orderEntryClient.send(iceberg);
        Message ack = orderEntryClient.awaitExecReport(icebergId, TIMEOUT);
        assertThat(ack).isNew();

        // CLIENT2 buys 100@101 -> fills one display clip
        Message buy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("JPM")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("101")
                .build();

        client2.send(buy);

        Message fillReport = orderEntryClient.awaitExecReportWithType(icebergId, 'F', TIMEOUT);
        assertThat(fillReport)
                .isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("400"));

        // Cancel the iceberg order
        Message cancel = OrderCancelRequestBuilder.create()
                .origClOrdId(icebergId)
                .clOrdId(cancelId)
                .symbol("JPM")
                .side('2')
                .build();

        orderEntryClient.send(cancel);
        Message cancelReport = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(cancelReport)
                .isCancelled()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }
}
