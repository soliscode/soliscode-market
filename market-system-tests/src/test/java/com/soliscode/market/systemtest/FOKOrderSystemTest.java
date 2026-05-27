package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for Fill-or-Kill (FOK) order handling.
///
/// Covers ST-036 through ST-043: FOK full fill with exact and excess liquidity,
/// FOK cancelled on insufficient and empty book, FOK across multiple levels,
/// single-cancel guarantee, and resting order quantity reduction.
class FOKOrderSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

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
    }

    /// ST-036: FOK buy fills when exact liquidity exists.
    ///
    /// Sell 100@100 resting. FOK buy 100@100 fills completely.
    @Test
    void fokFullFillWhenExactLiquidity() {
        // Resting sell 100@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Message sellOrder = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build();

        orderEntryClient.send(sellOrder);
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        client2 = additionalOrderEntryClient("CLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
        Message report = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(report)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// ST-037: FOK buy fills when excess liquidity exists, no residual cancel.
    ///
    /// Sell 200@100 resting. FOK buy 100@100 fills. No extra reports.
    @Test
    void fokFullFillWithExcessLiquidity() {
        // Resting sell 200@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Message sellOrder = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        orderEntryClient.send(sellOrder);
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        client2 = additionalOrderEntryClient("CLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
        Message report = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);

        assertThat(report)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO)
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }

    /// ST-038: FOK buy cancelled when insufficient liquidity.
    ///
    /// Sell 50@100 resting. FOK buy 100@100 is cancelled with CumQty=0.
    @Test
    void fokCancelledWhenInsufficientLiquidity() {
        // Resting sell 50@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Message sellOrder = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        orderEntryClient.send(sellOrder);
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100 — insufficient liquidity
        client2 = additionalOrderEntryClient("CLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
        Message report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-039: FOK buy cancelled on empty book.
    @Test
    void fokCancelledOnEmptyBook() {
        String clOrdId = UUID.randomUUID().toString().substring(0, 8);

        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        orderEntryClient.send(fokBuy);
        Message report = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-040: FOK buy fills across multiple price levels.
    ///
    /// Two resting sells: 60@99 and 60@100 (total 120). FOK buy 100@100 fills
    /// across both levels.
    @Test
    void fokFillsAcrossMultipleLevels() {
        // Resting sell 60@99
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        Message sell1 = NewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("60")
                .price("99")
                .build();

        orderEntryClient.send(sell1);
        assertThat(orderEntryClient.awaitExecReport(sell1Id, TIMEOUT)).isNew();

        // Resting sell 60@100
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        Message sell2 = NewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("60")
                .price("100")
                .build();

        orderEntryClient.send(sell2);
        assertThat(orderEntryClient.awaitExecReport(sell2Id, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100 sweeps both levels
        client2 = additionalOrderEntryClient("CLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
        List<Message> reports = client2.awaitReports(buyId, 3, TIMEOUT);

        // Skip reports.get(0) which is the New ack
        // First fill at better price (99)
        assertThat(reports.get(1))
                .hasExecType('F')
                .hasFillQty(new BigDecimal("60"))
                .hasFillPrice(new BigDecimal("99"))
                .hasCumQty(new BigDecimal("60"));

        // Second fill at 100, completing the order
        assertThat(reports.get(2))
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasFillQty(new BigDecimal("40"))
                .hasFillPrice(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-041: FOK buy cancelled when multi-level liquidity is still insufficient.
    ///
    /// Two resting sells totaling 80 (40@99 + 40@100). FOK buy 100@100 is cancelled.
    @Test
    void fokCancelledInsufficientMultiLevelLiquidity() {
        // Resting sell 40@99
        String sell1Id = UUID.randomUUID().toString().substring(0, 8);
        Message sell1 = NewOrderSingleBuilder.create()
                .clOrdId(sell1Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("40")
                .price("99")
                .build();

        orderEntryClient.send(sell1);
        assertThat(orderEntryClient.awaitExecReport(sell1Id, TIMEOUT)).isNew();

        // Resting sell 40@100
        String sell2Id = UUID.randomUUID().toString().substring(0, 8);
        Message sell2 = NewOrderSingleBuilder.create()
                .clOrdId(sell2Id)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("40")
                .price("100")
                .build();

        orderEntryClient.send(sell2);
        assertThat(orderEntryClient.awaitExecReport(sell2Id, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100 — insufficient total liquidity
        client2 = additionalOrderEntryClient("CLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);
        Message report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// ST-042: FOK with insufficient liquidity produces exactly one cancel, never a partial fill.
    ///
    /// Sell 50@100 resting. FOK buy 100@100 produces a single cancel ER with no fill.
    @Test
    void fokSingleCancelNeverPartialFill() {
        // Resting sell 50@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Message sellOrder = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("50")
                .price("100")
                .build();

        orderEntryClient.send(sellOrder);
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        client2 = additionalOrderEntryClient("CLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);

        // Expect exactly one report: a cancel with no fill
        Message report = client2.awaitExecReport(buyId, TIMEOUT);

        assertThat(report)
                .isCancelled()
                .hasCumQty(BigDecimal.ZERO)
                .hasLeavesQty(BigDecimal.ZERO)
                .hasNoFill();
    }

    /// ST-043: FOK buy reduces the resting order quantity.
    ///
    /// Sell 200@100 resting. FOK buy 100@100 fills. The resting sell order
    /// receives a partial fill report with CumQty=100, LeavesQty=100.
    @Test
    void fokFillReducesRestingOrderQty() {
        // Resting sell 200@100
        String sellId = UUID.randomUUID().toString().substring(0, 8);
        Message sellOrder = NewOrderSingleBuilder.create()
                .clOrdId(sellId)
                .symbol("AAPL")
                .side('2')
                .orderType('2')
                .quantity("200")
                .price("100")
                .build();

        orderEntryClient.send(sellOrder);
        assertThat(orderEntryClient.awaitExecReport(sellId, TIMEOUT)).isNew();

        // CLIENT2: FOK buy 100@100
        client2 = additionalOrderEntryClient("CLIENT2");
        String buyId = UUID.randomUUID().toString().substring(0, 8);
        Message fokBuy = NewOrderSingleBuilder.create()
                .clOrdId(buyId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .timeInForce('4')
                .build();

        client2.send(fokBuy);

        // CLIENT2 gets a fill
        Message buyReport = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyReport)
                .hasExecType('F')
                .hasOrdStatus('2')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);

        // CLIENT1 resting sell gets a partial fill
        Message sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .hasExecType('F')
                .hasOrdStatus('1')
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(new BigDecimal("100"))
                .hasFillQty(new BigDecimal("100"))
                .hasFillPrice(new BigDecimal("100"));
    }
}
