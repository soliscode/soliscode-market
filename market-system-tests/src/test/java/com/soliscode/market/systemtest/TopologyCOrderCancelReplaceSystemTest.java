/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for order cancel/replace (amend) via FIX wire.
///
/// Covers ST-008: cancel/replace price on a resting order,
/// and replace on a fully filled order (rejected).
///
/// T-0131 — transport migrated to Artio.
class TopologyCOrderCancelReplaceSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// ST-008: Submit buy 100@99, then cancel/replace to price=98.
    /// Expect ExecType=Replaced ('5').
    @Test
    void cancelReplaceRestingOrder() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("99")
                .build();

        artioOrderEntryClient.send(nos);
        artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);

        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("98"))
                .build();

        artioOrderEntryClient.send(replace);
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
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 100@100
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(buy);
        artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // CLIENT2 sells 100@100 -> full fill
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("ADBE")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);

        // Await trade on CLIENT1
        artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now try to replace the fully filled order
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(replaceId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("99"))
                .build();

        artioOrderEntryClient.send(replace);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }

    /// ST-200: Submit buy 200@100, partial fill 50, then cancel/replace price to 99.
    /// The replace should preserve CumQty=50, LeavesQty=150, and update the price.
    @Test
    void cancelReplacePartiallyFilledOrder() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String origId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 200@100
        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        artioOrderEntryClient.send(nos);
        FixView ack = artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);
        assertThat(ack).isNew();

        // CLIENT2 sells 50@100 -> partial fill on CLIENT1
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("ADBE")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        client2.send(sell);

        // Await partial fill on CLIENT1
        FixView partialFill = artioOrderEntryClient.awaitExecReportWithType(origId, 'F', TIMEOUT);
        assertThat(partialFill).isFill()
                .hasCumQty(new BigDecimal("50"))
                .hasLeavesQty(new BigDecimal("150"));

        // Cancel/replace to price=99, keeping OrderQty=200
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("200"))
                .price(new BigDecimal("99"))
                .build();

        artioOrderEntryClient.send(replace);
        FixView report = artioOrderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);

        assertThat(report)
                .hasExecType('5')
                .hasClOrdId(replaceId)
                .hasCumQty(new BigDecimal("50"))
                .hasLeavesQty(new BigDecimal("150"));
    }

    /// ST-201: Cancel/replace reducing OrderQty below CumQty is rejected.
    /// CLIENT1 rests buy 200@100, CLIENT2 sells 100@100 -> partial fill (CumQty=100).
    /// Attempt to reduce OrderQty to 50 (below CumQty) produces OrderCancelReject.
    @Test
    void cancelReplaceReduceQtyBelowCumQtyRejected() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 200@100
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        artioOrderEntryClient.send(buy);
        FixView ack = artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertThat(ack).isNew();

        // CLIENT2 sells 100@100 -> partial fill on CLIENT1 (CumQty=100, LeavesQty=100)
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("ADBE")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);

        FixView partialFill = artioOrderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(partialFill).isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("100"));

        // Attempt cancel/replace reducing OrderQty to 50 (below CumQty=100)
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(replaceId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("50"))
                .price(new BigDecimal("100"))
                .build();

        artioOrderEntryClient.send(replace);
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
    /// CLIENT2 rests sell 100@101. CLIENT1 rests buy 100@100. CLIENT1
    /// cancel/replaces upward to 101. The replacement crosses, fully fills
    /// against CLIENT2's resting sell, and the replacement order completes.
    @Test
    @DisplayName("cancel replace price up crosses book and fills")
    void cancelReplacePriceUpCrossesBookAndFills() {
        ArtioFixTestClient client2 = additionalArtioOrderEntryClient("ARTIOCCLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId  = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT2 rests sell 100@101
        Encoder sell = ArtioNewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("ADBE")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("101")
                .build();
        client2.send(sell);
        assertThat(client2.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT1 rests buy 100@100
        Encoder buy = ArtioNewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();
        artioOrderEntryClient.send(buy);
        assertThat(artioOrderEntryClient.awaitExecReport(buyId, TIMEOUT)).isNew();

        // Cancel/replace the buy upward to 101 — crosses the resting sell
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(replaceId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("101"))
                .build();
        artioOrderEntryClient.send(replace);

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
        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(nos);
        assertThat(artioOrderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        // Replace with side = SELL
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("ADBE")
                .side('2')              // SELL — flip side
                .orderType('2')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("100"))
                .build();

        artioOrderEntryClient.send(replace);
        FixView reject = artioOrderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }

    /// ST-202: Cancel/replace changing OrdType is rejected.
    /// OrdType is immutable on cancel/replace requests.
    @Test
    void cancelReplaceChangingOrdTypeRejected() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy limit 100@100
        Encoder nos = ArtioNewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("ADBE")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        artioOrderEntryClient.send(nos);
        FixView ack = artioOrderEntryClient.awaitExecReport(origId, TIMEOUT);
        assertThat(ack).isNew();

        // Attempt cancel/replace changing OrdType from Limit('2') to Market('1')
        Encoder replace = ArtioOrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(replaceId)
                .symbol("ADBE")
                .side('1')
                .orderType('1')
                .quantity(new BigDecimal("100"))
                .price(new BigDecimal("100"))
                .build();

        artioOrderEntryClient.send(replace);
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
    }
}
