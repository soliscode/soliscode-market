package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for order cancellation via FIX wire.
///
/// Covers ST-004 through ST-007: cancel resting order, cancel partially filled
/// order, cancel fully filled order (rejected), cancel unknown order (rejected).
class OrderCancelSystemTest extends TopologyASystemTest {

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
        }
    }

    /// ST-004: Submit a buy limit order, await New ack, then cancel it.
    /// Expect ExecType=Cancelled, LeavesQty=0.
    @Test
    void cancelRestingOrderAcknowledged() {
        String origId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(origId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(nos);
        orderEntryClient.awaitExecReport(origId, TIMEOUT);

        Message cancel = OrderCancelRequestBuilder.create()
                .origClOrdId(origId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build();

        orderEntryClient.send(cancel);
        Message report = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasClOrdId(cancelId)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-005: CLIENT1 rests buy 200@100, CLIENT2 sells 100@100 (partial fill),
    /// then CLIENT1 cancels the remainder. Expect ExecType=Cancelled, CumQty=100.
    @Test
    void cancelPartiallyFilledOrder() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 200@100
        Message buy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        orderEntryClient.send(buy);
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // CLIENT2 sells 100@100 -> partial fill on the buy
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);

        // Await the trade report on CLIENT1's buy (partial fill)
        orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now cancel the remaining 100
        Message cancel = OrderCancelRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build();

        orderEntryClient.send(cancel);
        Message report = orderEntryClient.awaitExecReport(cancelId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasClOrdId(cancelId)
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-006: After a full fill, attempting to cancel produces an OrderCancelReject.
    @Test
    void cancelFullyFilledOrderRejected() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 100@100
        Message buy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(buy);
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // CLIENT2 sells 100@100 -> full fill
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);

        // Await trade on CLIENT1
        orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        // Now try to cancel the fully filled order
        Message cancel = OrderCancelRequestBuilder.create()
                .origClOrdId(buyId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build();

        orderEntryClient.send(cancel);
        Message reject = orderEntryClient.awaitOrderCancelReject(cancelId, TIMEOUT);

        // OrderCancelReject (35=9) received
        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }

    /// ST-007: Cancel a non-existent order produces an OrderCancelReject.
    @Test
    void cancelUnknownOrderProducesReject() {
        String unknownOrigId = UUID.randomUUID().toString().substring(0, 8);
        String cancelId = UUID.randomUUID().toString().substring(0, 8);

        Message cancel = OrderCancelRequestBuilder.create()
                .origClOrdId(unknownOrigId)
                .clOrdId(cancelId)
                .symbol("AAPL")
                .side('1')
                .build();

        orderEntryClient.send(cancel);
        Message reject = orderEntryClient.awaitOrderCancelReject(cancelId, TIMEOUT);

        org.assertj.core.api.Assertions.assertThat(reject).isNotNull();
    }
}
