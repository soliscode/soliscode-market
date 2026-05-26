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
import com.soliscode.market.test.fix.builder.OrderCancelReplaceRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for cancel/replace (amend) effects on time priority.
///
/// Covers quantity-decrease preserving priority and quantity-increase
/// resetting priority. These are fundamental CLOB rules: reducing quantity
/// is a passive amendment that keeps the order's place in the queue, while
/// increasing quantity is treated as a new order for priority purposes.
class CancelReplaceFieldValidationSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;
    private FixTestClient client3;

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
    }

    @AfterEach
    void cleanUpAdditionalClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
        if (client3 != null) {
            client3.stop();
            client3 = null;
        }
    }

    /// Decreasing quantity on a cancel/replace preserves time priority.
    ///
    /// CLIENT1 buys 200@100 (rests first). CLIENT2 buys 100@100 (rests second).
    /// CLIENT1 amends quantity down to 150. CLIENT3 sells 100@100.
    /// CLIENT1 should fill first because quantity decrease preserves priority.
    @Test
    void cancelReplaceQuantityDown_preservesPriority() {
        client2 = additionalOrderEntryClient("CLIENT2");
        client3 = additionalOrderEntryClient("CLIENT3");

        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1: buy 200@100 (first in queue)
        Message buy1 = NewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        orderEntryClient.send(buy1);
        assertThat(orderEntryClient.awaitExecReport(buy1Id, TIMEOUT)).isNew();

        // CLIENT2: buy 100@100 (second in queue)
        Message buy2 = NewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(buy2);
        assertThat(client2.awaitExecReport(buy2Id, TIMEOUT)).isNew();

        // CLIENT1: amend quantity DOWN from 200 to 150 (preserves priority)
        Message replace = OrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buy1Id)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("150"))
                .price(new BigDecimal("100"))
                .build();

        orderEntryClient.send(replace);
        Message replaceReport = orderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaceReport)
                .hasExecType('5')
                .hasClOrdId(replaceId)
                .hasLeavesQty(new BigDecimal("150"));

        // CLIENT3: sell 100@100 — should match CLIENT1 first (priority preserved)
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client3.send(sell);

        // CLIENT1 should receive the fill (earlier order, priority preserved after qty decrease)
        Message buy1Fill = orderEntryClient.awaitExecReportWithType(replaceId, 'F', TIMEOUT);
        assertThat(buy1Fill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("50"))
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));

        // CLIENT3 (seller) should also receive a fill
        Message sellFill = client3.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// Increasing quantity on a cancel/replace resets time priority.
    ///
    /// CLIENT1 buys 100@100 (rests first). CLIENT2 buys 100@100 (rests second).
    /// CLIENT1 amends quantity UP to 300. CLIENT3 sells 100@100.
    /// CLIENT2 should fill first because CLIENT1's quantity increase reset its priority
    /// to the back of the queue.
    @Test
    void cancelReplaceQuantityUp_resetsPriority() {
        client2 = additionalOrderEntryClient("CLIENT2");
        client3 = additionalOrderEntryClient("CLIENT3");

        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);
        String replaceId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1: buy 100@100 (first in queue)
        Message buy1 = NewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(buy1);
        assertThat(orderEntryClient.awaitExecReport(buy1Id, TIMEOUT)).isNew();

        // CLIENT2: buy 100@100 (second in queue)
        Message buy2 = NewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(buy2);
        assertThat(client2.awaitExecReport(buy2Id, TIMEOUT)).isNew();

        // CLIENT1: amend quantity UP from 100 to 300 (resets priority to back of queue)
        Message replace = OrderCancelReplaceRequestBuilder.create()
                .origClOrdId(buy1Id)
                .clOrdId(replaceId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity(new BigDecimal("300"))
                .price(new BigDecimal("100"))
                .build();

        orderEntryClient.send(replace);
        Message replaceReport = orderEntryClient.awaitExecReportWithType(replaceId, '5', TIMEOUT);
        assertThat(replaceReport)
                .hasExecType('5')
                .hasClOrdId(replaceId)
                .hasLeavesQty(new BigDecimal("300"));

        // CLIENT3: sell 100@100 — should match CLIENT2 first (CLIENT1 lost priority)
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client3.send(sell);

        // CLIENT2 should receive the fill (it now has priority over amended CLIENT1)
        Message buy2Fill = client2.awaitExecReportWithType(buy2Id, 'F', TIMEOUT);
        assertThat(buy2Fill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));

        // CLIENT3 (seller) should also receive a fill
        Message sellFill = client3.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }
}
