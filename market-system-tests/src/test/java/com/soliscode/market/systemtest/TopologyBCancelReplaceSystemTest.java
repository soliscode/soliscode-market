package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelReplaceRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Cancel/replace scenarios on Topology B (Chronicle Queue transport, persistence enabled).
///
/// Mirrors `OrderCancelReplaceSystemTest` to verify that OrderCancelReplaceRequest
/// round-trips correctly through SBE serialization and Chronicle Queue.
@Tag("system")
class TopologyBCancelReplaceSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private FixTestClient client2;

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
    }

    @AfterEach
    void stopAdditionalClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// Submit buy 100@99, cancel/replace price to 98. Expect ExecType=Replaced ('5').
    @Test
    void cancelReplaceRestingOrder() {
        String origId = uid();
        String replaceId = uid();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("99").build());
        orderEntryClient.awaitExecReport(origId, TIMEOUT);

        orderEntryClient.send(OrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100")).price(new BigDecimal("98")).build());

        Message report = orderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(report)
                .hasExecType('5').hasClOrdId(replaceId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);
    }

    /// Replace on a fully-filled order produces OrderCancelReject (35=9).
    @Test
    void replaceOnFilledOrderRejected() {
        client2 = additionalOrderEntryClient("TBCLIENT2");

        String buyId = uid();
        String sellId = uid();
        String replaceId = uid();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("100").price("100").build());
        orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        orderEntryClient.send(OrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buyId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("100")).price(new BigDecimal("99")).build());

        Message reject = orderEntryClient.awaitOrderCancelReject(replaceId, TIMEOUT);
        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }

    /// Submit buy 200@100, partial fill 50, then cancel/replace price to 99.
    /// CumQty and LeavesQty survive the replace.
    @Test
    void cancelReplacePartiallyFilledOrder() {
        client2 = additionalOrderEntryClient("TBCLIENT2");

        String origId = uid();
        String sellId = uid();
        String replaceId = uid();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(origId).symbol("AAPL").side('1')
                .orderType('2').quantity("200").price("100").build());
        assertThat(orderEntryClient.awaitExecReport(origId, TIMEOUT)).isNew();

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("50").price("100").build());

        assertThat(orderEntryClient.awaitExecReportWithType(origId, 'F', TIMEOUT)).isFill()
                .hasCumQty(new BigDecimal("50")).hasLeavesQty(new BigDecimal("150"));

        orderEntryClient.send(OrderCancelReplaceRequestBuilder.create()
                .origClOrdId(origId).clOrdId(replaceId)
                .symbol("AAPL").side('1').orderType('2')
                .quantity(new BigDecimal("200")).price(new BigDecimal("99")).build());

        Message replaced = orderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaced).hasExecType('5')
                .hasCumQty(new BigDecimal("50")).hasLeavesQty(new BigDecimal("150"));
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
