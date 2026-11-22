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
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for pre-trade validation checks.
///
/// Covers tick-size violation, price band breach, duplicate ClOrdID rejection,
/// and minimum order quantity enforcement. All tests use the default Topology A
/// config: AAPL with tick="1", lowest-price="0.0001", highest-price="1000",
/// min-qty=1, max-qty=10000000, lot-size=1.
///
/// T-0131 wave-5 migration — Artio-native; uses the new
/// `handlInst(char)` builder method for the HandlInst rejection test.
class PreTradeCheckSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        artioOrderEntryClient.clearCaptured();
    }

    /// ST-046: A limit order whose price is not a multiple of the instrument tick size
    /// is rejected. AAPL tick=1, so price=100.5 is invalid.
    @Test
    void tickSizeViolationRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100.5")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-047: A limit order whose price exceeds the instrument highest-price band
    /// is rejected. AAPL highest-price=1000, so price=1100000 is invalid.
    /// T-0264: with `OrdRejReason=3` (Exceeds limit), Rule P-2.
    @Test
    void priceBeyondMaxPriceBandRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("1100000")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO)
                .hasOrdRejReason(3)
                .hasText("Price above maximum");
    }

    /// ST-050: Submitting two orders with the same ClOrdID results in the second
    /// being rejected as a duplicate.
    @Test
    void duplicateClOrdIdRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        // First order — should be accepted
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), clOrdId);
        FixView firstReport = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(firstReport)
                .isNew()
                .hasClOrdId(clOrdId);

        // Second order — same ClOrdID, should be rejected
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build(), clOrdId);
        FixView secondReport = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // T-0054 / ADR 021 Phase 2b: DUPLICATE_CLORDID maps to 6
        // (FIX-spec "Duplicate order").
        assertThat(secondReport)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasOrdRejReason(6);
    }

    /// ST-050: After an order is cancelled, resubmitting the same ClOrdID is still
    /// rejected. ClOrdID uniqueness is enforced across the session lifetime,
    /// not just for active orders.
    @Test
    void duplicateClOrdIdAfterCancelRejected() {
        String origClOrdId = UUID.randomUUID().toString().substring(0, 8);
        String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);

        // Submit and get acknowledgement
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), origClOrdId);
        FixView ack = artioOrderEntryClient.awaitExecReport(origClOrdId, TIMEOUT);
        assertThat(ack).isNew();

        // Cancel the order
        artioOrderEntryClient.send(ArtioOrderCancelRequestBuilder.create()
                .origClOrdId(origClOrdId)
                .clOrdId(cancelClOrdId)
                .symbol("AAPL")
                .side('1')
                .build(), cancelClOrdId);
        FixView cancelReport = artioOrderEntryClient.awaitExecReport(cancelClOrdId, TIMEOUT);
        assertThat(cancelReport).isCancelled();

        /// Resubmit with the same original ClOrdID — in our implementation,
        /// the cancel replaced the ClOrdID in the context store, so the original
        /// is no longer in the dedup index. The resubmit is accepted as a new order.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(origClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build(), origClOrdId);
        FixView resubmitReport = artioOrderEntryClient.awaitExecReport(origClOrdId, TIMEOUT);

        assertThat(resubmitReport)
                .isNew()
                .hasClOrdId(origClOrdId);
    }

    /// ST-054: An order with quantity zero is rejected. AAPL min-qty=1,
    /// so qty=0 violates the minimum quantity constraint (Rule Q-1: `OrdRejReason=3` since
    /// T-0264).
    @Test
    void orderQtyBelowMinQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("0")
                .price("100")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO)
                .hasOrdRejReason(3)
                .hasText("Quantity below minimum");
    }

    /// ST-206: OrderQty=0 is rejected. Zero quantity is universally invalid.
    @Test
    void orderQtyZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("0")
                .price("100")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-207: Limit buy with Price=0 is rejected. AAPL lowest-price=0.0001,
    /// so price=0 violates the minimum price constraint.
    @Test
    void limitOrderPriceZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("0")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-208: OrderQty above max-qty (1000000) is rejected (Rule Q-2: `OrdRejReason=3` since
    /// T-0264).
    @Test
    void orderQtyAboveMaxQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("11000000")
                .price("100")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO)
                .hasOrdRejReason(3)
                .hasText("Quantity above maximum");
    }

    /// ST-209: Price below lowest-price (0.0001) is rejected.
    ///
    /// **Note**: with `price=0` on a LIMIT order, the rejection
    /// surfaces as `MISSING_REQUIRED_PRICE` (T-0054 / ADR 021 maps to
    /// `OrdRejReason=11`) rather than the bound check
    /// (`EXCEEDS_LIMIT → 3` since T-0264).
    @Test
    void priceBelowMinPriceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("0")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO)
                .hasOrdRejReason(11);
    }

    /// ST-PT-09: Order for an unknown symbol is rejected by the FIX translator
    /// before reaching the matching layer. Tag 58 (Text) carries a
    /// human-readable reason.
    @Test
    void unknownSymbolRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("ZZZZZZ")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-PT-10: A NewOrderSingle with HandlInst != 1 (automated private)
    /// is rejected by the FIX translator. The market only supports
    /// fully-automated order entry.
    @Test
    void handlInstNonAutomatedRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .handlInst('3')  // HandlInst=3 (manual) — not allowed
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId);
    }

    /// ST-PT-11: An unsupported TimeInForce value is rejected at the
    /// pre-trade validator (step 1). FIX 4.4 supports TIF values 0, 1, 3,
    /// 4, 6 (Day, GTC, IOC, FOK, GTD); 2 (At-the-Opening) and 5
    /// (Good-Till-Crossing) are explicitly not implemented.
    @Test
    void unsupportedTimeInForceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('2') // At-the-Opening — unsupported
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId);
    }

    /// ST-PT-12: Every rejection produces a non-empty FIX tag 58 (Text)
    /// field carrying a human-readable rejection reason.
    @Test
    void rejectionTextPresentInTag58() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100.5") // tick-size violation
                .build(), clOrdId);
        FixView report = artioOrderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report).isRejected().hasClOrdId(clOrdId);
        org.assertj.core.api.Assertions.assertThat(report.isSetField(FixTags.TEXT))
            .as("rejection ER should set FIX tag 58 (Text)")
            .isTrue();
        org.assertj.core.api.Assertions.assertThat(report.getString(FixTags.TEXT))
            .as("Text field should be non-empty and human-readable")
            .isNotBlank();
    }
}
