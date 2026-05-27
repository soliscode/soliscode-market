package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for price-time priority matching via FIX wire.
///
/// Covers ST-012: when two orders rest at the same price,
/// the earlier order is filled first (FIFO).
class TopologyCPriceTimePrioritySystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private FixTestClient client2;
    private FixTestClient client3;

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
    }

    /// ST-012: CLIENT1 and CLIENT2 both sell 100@100. CLIENT3 buys 100@100.
    /// CLIENT1's order (submitted first) should fill; CLIENT2's order remains resting.
    @Test
    void priceTimePriorityFillsEarlierOrderFirst() {
        client2 = additionalOrderEntryClient("CCLIENT2");
        client3 = additionalOrderEntryClient("CCLIENT3");

        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests sell 100@100 (first)
        Message sell1 = NewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("INTC")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(sell1);
        orderEntryClient.awaitExecReport(sell1Id, TIMEOUT);

        // CLIENT2 rests sell 100@100 (second)
        Message sell2 = NewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("INTC")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell2);
        client2.awaitExecReport(sell2Id, TIMEOUT);

        // CLIENT3 buys 100@100 -> should match CLIENT1's sell (FIFO)
        Message buy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("INTC")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client3.send(buy);

        // CLIENT1 should receive a fill (earlier order has priority)
        Message sell1Fill = orderEntryClient.awaitExecReportWithType(sell1Id, 'F', TIMEOUT);

        assertThat(sell1Fill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        // CLIENT3 (buyer) should also receive a fill
        Message buyFill = client3.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(buyFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));
    }
}
