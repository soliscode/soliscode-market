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

/// System tests for full order matching via FIX wire.
///
/// Covers ST-009: two clients with opposing limit orders cross,
/// both receive fill reports. Also covers price improvement scenario
/// where aggressor price is better than resting price.
class FullMatchSystemTest extends TopologyASystemTest {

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

    /// ST-009: CLIENT1 rests buy 100@100, CLIENT2 sells 100@100.
    /// Both sides receive ExecType=Trade(F), LeavesQty=0, CumQty=100,
    /// LastPx=100, LastQty=100.
    @Test
    void fullMatchBothSidesFilled() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String buyId = UUID.randomUUID().toString().substring(0, 8);
        String sellId = UUID.randomUUID().toString().substring(0, 8);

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

        // CLIENT2 sells 100@100 -> crosses with resting buy
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);

        // Await trade reports on both sides
        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        assertThat(buyFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        assertThat(sellFill)
                .hasExecType('F')
                .hasLeavesQty(BigDecimal.ZERO)
                .hasCumQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));
    }

    /// Aggressor price is higher than resting price: fill occurs at resting price.
    /// CLIENT1 buys at 105, CLIENT2 sells at 100 -> fill at 100.
    @Test
    void aggressorPriceHigher_fillsAtRestingPrice() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT2 rests sell 100@100
        Message sell = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        client2.send(sell);
        client2.awaitExecReport(sellId, TIMEOUT);

        // CLIENT1 buys at 105 -> crosses with resting sell at 100
        Message buy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("105")
                .build();

        orderEntryClient.send(buy);

        Message buyFill = orderEntryClient.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);

        // Fill at resting price (100), not aggressor price (105)
        assertThat(buyFill)
                .hasExecType('F')
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));

        assertThat(sellFill)
                .hasExecType('F')
                .hasFillPrice(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"));
    }
}
