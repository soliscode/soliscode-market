/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for order cancel/replace (amend) via FIX wire.
///
/// Covers ST-008: cancel/replace price on a resting order,
/// and replace on a fully filled order (rejected).
///
/// T-0131 wave-2 migration — uses the cancel/replace encoder from
/// [ArtioOrderCancelReplaceRequestBuilder] (landed in `c64d60c`).
class OrderCancelReplaceSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-008: Submit buy 100@99, then cancel/replace to price=98.
    /// Expect ExecType=Replaced ('5').
    @Test
    void cancelReplaceRestingOrder() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build(), origId);
        artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);

        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("98"))
                .build(), replaceId);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);

        assertThat(report)
                .hasExecType('5')
                .hasClOrdId(replaceId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);
    }

    /// Replace on a fully filled order produces an OrderCancelReject.
    @Test
    void replaceOnFilledOrderRejected() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 100@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), buyId);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // ARTIOCLIENT2 sells 100@100 -> full fill
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), sellId);

        // Await trade on ARTIOCLIENT1
        artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now try to replace the fully filled order
        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("99"))
                .build(), replaceId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }

    /// ST-200: Submit buy 200@100, partial fill 50, then cancel/replace price to 99.
    /// The replace should preserve CumQty=50, LeavesQty=150, and update the price.
    @Test
    void cancelReplacePartiallyFilledOrder() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String origId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 200@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build(), origId);
        FixView ack = artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);
        assertThat(ack).isNew();

        // ARTIOCLIENT2 sells 50@100 -> partial fill on ARTIOCLIENT1
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build(), sellId);

        // Await partial fill on ARTIOCLIENT1
        FixView partialFill = artioOrderEntryClient.awaitExecReportWithType(origId, 'F', TIMEOUT);
        assertThat(partialFill).isFill()
                .hasCumQty(new BigDecimal("50"))
                .hasLeavesQty(new BigDecimal("150"));

        // Cancel/replace to price=99, keeping OrderQty=200
        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("200"))
                .price(new BigDecimal("99"))
                .build(), replaceId);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);

        assertThat(report)
                .hasExecType('5')
                .hasClOrdId(replaceId)
                .hasCumQty(new BigDecimal("50"))
                .hasLeavesQty(new BigDecimal("150"));
    }

    /// ST-201: Cancel/replace reducing OrderQty below CumQty is rejected.
    /// ARTIOCLIENT1 rests buy 200@100, ARTIOCLIENT2 sells 100@100 -> partial fill
    /// (CumQty=100). Attempt to reduce OrderQty to 50 (below CumQty) produces
    /// OrderCancelReject.
    @Test
    void cancelReplaceReduceQtyBelowCumQtyRejected() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy 200@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build(), buyId);
        FixView ack = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(ack).isNew();

        // ARTIOCLIENT2 sells 100@100 -> partial fill on ARTIOCLIENT1 (CumQty=100,
        // LeavesQty=100)
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), sellId);

        FixView partialFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(partialFill).isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("100"));

        // Attempt cancel/replace reducing OrderQty to 50 (below CumQty=100)
        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("50"))
                .price(new BigDecimal("100"))
                .build(), replaceId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
        // T-0219 (ST-201): an OrderCancelReject, not a Replace confirmation. The order keeps
        // its remaining 100 and still answers to its own ClOrdID.
        org.assertj.core.api.Assertions.assertThat(reject.msgType()).isEqualTo("9");
        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('2');
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).as("partially filled").isEqualTo('1');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(99);
        org.assertj.core.api.Assertions.assertThat(reject.getString(58))
                .isEqualTo("OrderQty must exceed the quantity already filled");
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(buyId);
    }

    /// ST-203: Cancel/replace whose new price crosses the opposite book sweeps
    /// the resting liquidity and produces fills. Drives the engine
    /// processCancelReplace path with intermediate FILL events plus a final
    /// REPLACE event.
    ///
    /// ARTIOCLIENT2 rests sell 100@101. ARTIOCLIENT1 rests buy 100@100.
    /// ARTIOCLIENT1 cancel/replaces upward to 101. The replacement crosses,
    /// fully fills against ARTIOCLIENT2's resting sell, and the replacement
    /// order completes.
    @Test
    @DisplayName("cancel replace price up crosses book and fills")
    void cancelReplacePriceUpCrossesBookAndFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId  = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT2 rests sell 100@101
        client2.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("101")
                .build(), sellId);
        assertThat(client2.awaitExecReport(sellId, TIMEOUT)).isNew();

        // ARTIOCLIENT1 rests buy 100@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), buyId);
        assertThat(artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT)).isNew();

        // Cancel/replace the buy upward to 101 — crosses the resting sell
        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("101"))
                .build(), replaceId);

        // Expect a fill event for the replacement (cumQty=100, leavesQty=0)
        FixView fill = artioOrderEntryClient.awaitExecReportWithType(replaceId, 'F', TIMEOUT);
        assertThat(fill)
                .isFill()
                .hasClOrdId(replaceId)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("101"))
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-204: Cancel/replace that flips the side is rejected at the session
    /// layer (FIXTranslator). Side is immutable on cancel/replace.
    @Test
    @DisplayName("cancel replace side change rejected")
    void cancelReplaceSideChangeRejected() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // Rest a buy
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), origId);
        FixView ack = artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);
        assertThat(ack).isNew();

        // Replace with side = SELL
        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('2')              // SELL — flip side
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("100"))
                .build(), replaceId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
        // T-0214: a response to a cancel/replace request (434=2) for a known, open order: its
        // real OrderID and status; no specific FIX reason fits a side change, so 102=99.
        org.assertj.core.api.Assertions.assertThat(reject.msgType()).isEqualTo("9");
        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('2');
        org.assertj.core.api.Assertions.assertThat(reject.getString(37)).isEqualTo(ack.getString(37));
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).isEqualTo('0');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(99);
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(origId);
    }

    /// ST-202: Cancel/replace changing OrdType is rejected.
    /// OrdType is immutable on cancel/replace requests.
    @Test
    void cancelReplaceChangingOrdTypeRejected() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // ARTIOCLIENT1 rests buy limit 100@100
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), origId);
        FixView ack = artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);
        assertThat(ack).isNew();

        // Attempt cancel/replace changing OrdType from Limit('2') to Market('1')
        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('1')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("100"))
                .build(), replaceId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
        // T-0219 (ST-202): an OrderCancelReject; the order is unchanged.
        org.assertj.core.api.Assertions.assertThat(reject.msgType()).isEqualTo("9");
        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('2');
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).isEqualTo('0');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(99);
        org.assertj.core.api.Assertions.assertThat(reject.getString(58))
                .isEqualTo("OrdType cannot be changed via cancel/replace");
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(origId);

        // The refused replace left no trace: the order is cancelled by its original ClOrdID.
        String cancelId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build(), cancelId);
        FixView cancelled = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        assertThat(cancelled).isCancelled().hasClOrdId(cancelId);
        org.assertj.core.api.Assertions.assertThat(cancelled.getString(41)).isEqualTo(origId);
    }

    /// T-0286 (the simulator's M-19): an order replaced to a larger quantity can be cancelled after
    /// its fills pass the original quantity. Before, the session layer kept the original quantity:
    /// its leaves reached 0 at a cumulative 100, and it refused the cancel itself as "Order already
    /// terminal" while the order went on trading.
    ///
    /// NEW buy 100, fills of 40 and 40, replace to 180 (filled + 100), a fill of 30 (cumulative
    /// 110, past the original 100), then cancel: the cancel is confirmed, with nothing left open.
    @Test
    void cancelAfterAReplaceRaisedTheQuantityAndFillsPassedTheOriginal() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build(), origId);
        assertThat(artioOrderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        sell(client2, "40");
        sell(client2, "40");
        artioOrderEntryClient.awaitReports(origId, 2, TIMEOUT);

        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId).symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("180")).price(new BigDecimal("100")).build(), replaceId);
        FixView replaced = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaced).hasCumQty(new BigDecimal("80")).hasLeavesQty(new BigDecimal("100"));
        org.assertj.core.api.Assertions.assertThat(new BigDecimal(replaced.getString(38)))
                .as("the Replaced report's OrderQty").isEqualByComparingTo("180");

        sell(client2, "30");
        FixView fill = artioOrderEntryClient.awaitExecReportWithType(replaceId, 'F', TIMEOUT);
        assertThat(fill).hasCumQty(new BigDecimal("110")).hasLeavesQty(new BigDecimal("70"));

        artioOrderEntryClient.send(com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(replaceId).clOrdId(cancelId).symbol("AAPL").side('1').build(), cancelId);
        FixView cancelled = artioOrderEntryClient.awaitExecReport(cancelId, TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(cancelled.msgType())
                .as("an execution report, not an OrderCancelReject").isEqualTo("8");
        assertThat(cancelled).isCancelled().hasClOrdId(cancelId)
                .hasCumQty(new BigDecimal("110")).hasLeavesQty(BigDecimal.ZERO);
    }

    private static void sell(final ArtioFixTestClient seller, final String quantity) {
        String id = UUID.randomUUID().toString().substring(0, 8);
        seller.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('2').orderType('2')
                .quantity(quantity).price("100").build(), id);
        seller.awaitExecReportWithType(id, 'F', TIMEOUT);
    }

    /// T-0214: a cancel/replace for an order the venue does not know is rejected as a
    /// response to a cancel/replace request (434=2), "unknown order" (102=1), OrderID NONE.
    @Test
    void cancelReplaceUnknownOrderRejectedAsUnknownOrder() {
        String unknownOrigId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(unknownOrigId)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("100"))
                .build(), replaceId);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject.getChar(434)).isEqualTo('2');
        org.assertj.core.api.Assertions.assertThat(reject.getInt(102)).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(reject.getString(37)).isEqualTo("NONE");
        org.assertj.core.api.Assertions.assertThat(reject.getChar(39)).isEqualTo('8');
        org.assertj.core.api.Assertions.assertThat(reject.getString(41)).isEqualTo(unknownOrigId);
    }
}
