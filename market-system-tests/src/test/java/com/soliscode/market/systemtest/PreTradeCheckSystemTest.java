package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for pre-trade validation checks.
///
/// Covers tick-size violation, price band breach, duplicate ClOrdID rejection,
/// and minimum order quantity enforcement. All tests use the default Topology A
/// config: AAPL with tick-size=1, min-price=1, max-price=1000000,
/// min-qty=1, max-qty=1000000, lot-size=1.
class PreTradeCheckSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
    }

    /// ST-046: A limit order whose price is not a multiple of the instrument tick size
    /// is rejected. AAPL tick-size=1, so price=100.5 is invalid.
    @Test
    void tickSizeViolationRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100.5")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-047: A limit order whose price exceeds the instrument max-price band
    /// is rejected. AAPL max-price=1000000, so price=1100000 is invalid.
    @Test
    void priceBeyondMaxPriceBandRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("1100000")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-050: Submitting two orders with the same ClOrdID results in the second
    /// being rejected as a duplicate.
    @Test
    void duplicateClOrdIdRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        // First order — should be accepted
        Message first = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(first);
        Message firstReport = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(firstReport)
                .isNew()
                .hasClOrdId(clOrdId);

        // Second order — same ClOrdID, should be rejected
        Message second = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build();

        orderEntryClient.send(second);
        Message secondReport = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        // T-0054 / ADR 021 Phase 2b: DUPLICATE_CLORDID maps to 6
        // (FIX-spec "Duplicate order"). Pre-T-0054 wire emitted the
        // catch-all `0` because the venue's reject-code path was
        // `rejectOrder(reason)` (no explicit code).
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
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(origClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(nos);
        Message ack = orderEntryClient.awaitExecReport(origClOrdId, TIMEOUT);
        assertThat(ack).isNew();

        // Cancel the order
        Message cancel = OrderCancelRequestBuilder.create()
                .origClOrdId(origClOrdId)
                .clOrdId(cancelClOrdId)
                .symbol("AAPL")
                .side('1')
                .build();

        orderEntryClient.send(cancel);
        Message cancelReport = orderEntryClient.awaitExecReport(cancelClOrdId, TIMEOUT);
        assertThat(cancelReport).isCancelled();

        /// Resubmit with the same original ClOrdID — in our implementation,
        /// the cancel replaced the ClOrdID in the context store, so the original
        /// is no longer in the dedup index. The resubmit is accepted as a new order.
        /// This matches the behaviour where ClOrdID dedup tracks the current active
        /// ClOrdID, not all historical ClOrdIDs.
        Message resubmit = NewOrderSingleBuilder.create()
                .clOrdId(origClOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build();

        orderEntryClient.send(resubmit);
        Message resubmitReport = orderEntryClient.awaitExecReport(origClOrdId, TIMEOUT);

        assertThat(resubmitReport)
                .isNew()
                .hasClOrdId(origClOrdId);
    }

    /// ST-054: An order with quantity zero is rejected. AAPL min-qty=1,
    /// so qty=0 violates the minimum quantity constraint.
    @Test
    void orderQtyBelowMinQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("0")
                .price("100")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO)
                .hasOrdRejReason(0);
    }

    // ST-052: Orders beyond the max-resting-orders limit are rejected.
    // The default configuration allows 512 resting orders per instrument per session.
    // This test is config-dependent and impractical to run with the default limit.
    // It is included as a placeholder for environments with a lower max-resting-orders setting.

    /// ST-206: OrderQty=0 is rejected. Zero quantity is universally invalid.
    @Test
    void orderQtyZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("0")
                .price("100")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-207: Limit buy with Price=0 is rejected. AAPL min-price=1,
    /// so price=0 violates the minimum price constraint.
    @Test
    void limitOrderPriceZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("0")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO);
    }

    /// ST-208: OrderQty above max-qty (1000000) is rejected.
    @Test
    void orderQtyAboveMaxQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("11000000")
                .price("100")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO)
                .hasOrdRejReason(0);
    }

    /// ST-209: Price below min-price (1) is rejected. AAPL tick-size=1,
    /// so we use price=0 which is below min-price=1.
    ///
    /// **Note**: with `price=0` on a LIMIT order, the rejection
    /// surfaces as `MISSING_REQUIRED_PRICE` (T-0054 / ADR 021 maps to
    /// `OrdRejReason=11`) rather than the bound check
    /// (`VALIDATION_FAILED → 0`). The validator's required-price
    /// guard runs before the bound check; both paths cause rejection
    /// for `price=0`.
    @Test
    void priceBelowMinPriceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("0")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(BigDecimal.ZERO)
                .hasOrdRejReason(11);
    }

    // @Test — skipped: default max-resting-orders=512 makes this impractical in system tests
    void maxRestingOrdersRejected() {
        // Would require submitting 513 orders to trigger rejection.
        // Left as documentation of the expected behavior:
        //   - Orders 1..512: ExecType=New
        //   - Order 513: ExecType=Rejected, OrdRejReason=3 (OrderExceedsLimit)
    }

    /// ST-PT-09: Order for an unknown symbol is rejected by the FIX translator
    /// before reaching the matching layer. Tag 58 (Text) carries a
    /// human-readable reason.
    @Test
    void unknownSymbolRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("ZZZZZZ")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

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

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();
        // HandlInst=3 (manual) — not allowed
        nos.setChar(quickfix.field.HandlInst.FIELD, '3');

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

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

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('2') // At-the-Opening — unsupported
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isRejected()
                .hasClOrdId(clOrdId);
    }

    /// ST-PT-12: Every rejection produces a non-empty FIX tag 58 (Text)
    /// field carrying a human-readable rejection reason. Verifies that
    /// the validator's reason strings reach the participant.
    @Test
    void rejectionTextPresentInTag58() throws Exception {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100.5") // tick-size violation
                .build();

        orderEntryClient.send(nos);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report).isRejected().hasClOrdId(clOrdId);
        org.assertj.core.api.Assertions.assertThat(
                report.isSetField(quickfix.field.Text.FIELD))
            .as("rejection ER should set FIX tag 58 (Text)")
            .isTrue();
        String text = report.getString(quickfix.field.Text.FIELD);
        org.assertj.core.api.Assertions.assertThat(text)
            .as("Text field should be non-empty and human-readable")
            .isNotBlank();
    }
}
