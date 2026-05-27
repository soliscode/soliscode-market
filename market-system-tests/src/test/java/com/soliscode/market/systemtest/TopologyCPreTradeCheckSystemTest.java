package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015 phase 2 third batch tier 3: Topology-C port of
/// `PreTradeCheckSystemTest`.
/// Covers tick-size, price-band, quantity, duplicate ClOrdID, and symbol
/// validation checks across the Aeron primary↔relay split.
@Tag("system")
class TopologyCPreTradeCheckSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Test
    void tickSizeViolationRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100.5").build();
        orderEntryClient.send(nos);
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void priceBeyondMaxPriceBandRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("1100000").build();
        orderEntryClient.send(nos);
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void duplicateClOrdIdRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isNew().hasClOrdId(clOrdId);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("101").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId).hasOrdRejReason(6);
    }

    @Test
    void duplicateClOrdIdAfterCancelRejected() {
        String origClOrdId = UUID.randomUUID().toString().substring(0, 8);
        String cancelClOrdId = UUID.randomUUID().toString().substring(0, 8);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(origClOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(orderEntryClient.awaitExecReport(origClOrdId, TIMEOUT)).isNew();

        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .origClOrdId(origClOrdId).clOrdId(cancelClOrdId)
                .symbol("AAPL").side('1').build());
        assertThat(orderEntryClient.awaitExecReport(cancelClOrdId, TIMEOUT)).isCancelled();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(origClOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("101").build());
        assertThat(orderEntryClient.awaitExecReport(origClOrdId, TIMEOUT))
                .isNew().hasClOrdId(origClOrdId);
    }

    @Test
    void orderQtyBelowMinQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("0").price("100").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO).hasOrdRejReason(0);
    }

    @Test
    void orderQtyZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("0").price("100").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void limitOrderPriceZeroRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("0").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void orderQtyAboveMaxQtyRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("11000000").price("100").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO).hasOrdRejReason(0);
    }

    @Test
    void priceBelowMinPriceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("0").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO).hasOrdRejReason(11);
    }

    @Test
    void unknownSymbolRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("ZZZZZZ").side('1').orderType('2')
                .quantity("100").price("100").build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId)
                .hasLeavesQty(BigDecimal.ZERO).hasCumQty(BigDecimal.ZERO);
    }

    @Test
    void handlInstNonAutomatedRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build();
        nos.setChar(quickfix.field.HandlInst.FIELD, '3');
        orderEntryClient.send(nos);
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId);
    }

    @Test
    void unsupportedTimeInForceRejected() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").timeInForce('2').build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isRejected().hasClOrdId(clOrdId);
    }

    @Test
    void rejectionTextPresentInTag58() throws Exception {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100.5").build());
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(report).isRejected().hasClOrdId(clOrdId);
        org.assertj.core.api.Assertions.assertThat(
                report.isSetField(quickfix.field.Text.FIELD))
            .as("rejection ER should set FIX tag 58 (Text)").isTrue();
        org.assertj.core.api.Assertions.assertThat(
                report.getString(quickfix.field.Text.FIELD))
            .as("Text field should be non-empty and human-readable").isNotBlank();
    }
}
