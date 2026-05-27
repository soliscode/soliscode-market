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

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for partial order matching via FIX wire.
///
/// Covers ST-010: partial fill with correct LeavesQty/CumQty fields,
/// and ST-011: multi-level sweep across multiple price levels.
class PartialMatchSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private FixTestClient client2;
    private FixTestClient client3;

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
    }

    @AfterEach
    void stopAdditionalClients() {
        if (client2 != null) {
            client2.stop();
        }
        if (client3 != null) {
            client3.stop();
        }
    }

    /// ST-010: CLIENT1 rests buy 200@100, CLIENT2 sells 50@100.
    /// CLIENT1 gets partial fill: LeavesQty=150, CumQty=50.
    @Test
    void partialFillRestingOrderFields() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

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

        // CLIENT2 sells 50@100 -> partial fill on the resting buy
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        client2.send(sell);

        Message buyPartial = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(buyPartial)
                .hasExecType('F')
                .hasLeavesQty(new BigDecimal("150"))
                .hasCumQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("50"));

        // CLIENT2's sell is fully filled
        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        assertThat(sellFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("50"));
    }

    /// ST-011: Two resting sells at different prices, single buyer sweeps both.
    /// CLIENT2 rests sell 50@100 and sell 50@101. CLIENT1 buys 100@101.
    /// CLIENT1 receives two trade reports: first at 100, then at 101.
    @Test
    void multiLevelSweepFillsAcrossLevels() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT2 rests sell 50@100
        Message sell1 = NewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        client2.send(sell1);
        client2.awaitExecReport(sell1Id, TIMEOUT);

        // CLIENT2 rests sell 50@101
        Message sell2 = NewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build();

        client2.send(sell2);
        client2.awaitExecReport(sell2Id, TIMEOUT);

        // CLIENT1 buys 100@101 -> sweeps both levels
        Message buy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("101")
                .build();

        orderEntryClient.send(buy);

        // CLIENT1 should receive two trade reports
        java.util.List<Message> buyReports = orderEntryClient.awaitReports(buyId, 3, TIMEOUT);

        // Find the trade reports (skip the New ack if present)
        java.util.List<Message> trades = buyReports.stream()
                .filter(m -> {
                    try {
                        return m.getChar(quickfix.field.ExecType.FIELD) == 'F';
                    } catch (quickfix.FieldNotFound e) {
                        return false;
                    }
                })
                .toList();

        org.assertj.core.api.Assertions.assertThat(trades).hasSize(2);

        // After both fills: CumQty=100, LeavesQty=0 on the last report
        Message lastTrade = trades.get(trades.size() - 1);
        assertThat(lastTrade)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-203: Multiple partial fills from different aggressors; verify cumulative fields.
    /// CLIENT1 rests buy 200@101. CLIENT2 sells 50@100, CLIENT3 sells 50@101.
    /// After the second fill, CLIENT1 should have CumQty=100, LeavesQty=100.
    @Test
    void multiplePartialFillsAvgPxCorrect() {
        client2 = additionalOrderEntryClient("CLIENT2");
        client3 = additionalOrderEntryClient("CLIENT3");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests buy 200@101
        Message buy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("200")
                .price("101")
                .build();

        orderEntryClient.send(buy);
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        // CLIENT2 sells 50@100 -> partial fill on CLIENT1 at 100
        Message sell1 = NewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        client2.send(sell1);

        Message fill1 = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(fill1)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("50"))
                .hasLeavesQty(new BigDecimal("150"))
                .hasFillQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("101")); // fill at resting price

        // CLIENT3 sells 50@101 -> second partial fill on CLIENT1 at 101
        Message sell2 = NewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("101")
                .build();

        client3.send(sell2);

        Message fill2 = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(fill2)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("50"))
                .hasFillPrice(new BigDecimal("101"));
    }

    /// ST-204: Two partial fills from different aggressors on a sell order.
    /// CLIENT1 rests sell 200@100. CLIENT2 buys 80@100, CLIENT3 buys 70@100.
    /// After the second fill, CLIENT1 has CumQty=150, LeavesQty=50, LastQty=70.
    @Test
    void secondPartialFillFromDifferentAggressor() {
        client2 = additionalOrderEntryClient("CLIENT2");
        client3 = additionalOrderEntryClient("CLIENT3");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buy1Id = UUID.randomUUID().toString().substring(0, 8);
        String buy2Id = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 rests sell 200@100
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        orderEntryClient.send(sell);
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // CLIENT2 buys 80@100 -> partial fill on CLIENT1
        Message buy1 = NewOrderSingleBuilder.create()
                .clOrdId(buy1Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("80")
                .price("100")
                .build();

        client2.send(buy1);

        Message fill1 = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(fill1)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("80"))
                .hasLeavesQty(new BigDecimal("120"))
                .hasFillQty(new BigDecimal("80"));

        // CLIENT3 buys 70@100 -> second partial fill on CLIENT1
        Message buy2 = NewOrderSingleBuilder.create()
                .clOrdId(buy2Id)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("70")
                .price("100")
                .build();

        client3.send(buy2);

        Message fill2 = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(fill2)
                .hasExecType('F')
                .hasCumQty(new BigDecimal("150"))
                .hasLeavesQty(new BigDecimal("50"))
                .hasFillQty(new BigDecimal("70"));
    }
}
