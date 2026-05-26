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
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// Smoke tests for core order lifecycle on Topology B
/// (persistence enabled).
///
/// Re-runs the fundamental order operations (new, cancel, match,
/// cancel/replace) with Chronicle Queue persistence active. This
/// validates that `EventLogWriter`, `BookChangedLogWriter`,
/// `WatermarkStore`, and the event copy ring buffer do not
/// interfere with normal matching behavior.
///
/// Each test mirrors an equivalent Topology A system test but runs
/// against the `topology-b` Spring profile.
@Tag("system")
class TopologyBSmokeTest extends TopologyBSystemTest {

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

    /// New limit order is acknowledged with ExecType=New.
    @Test
    void newOrder_acknowledged() {
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .build());
        assertThat(orderEntryClient.awaitExecReport(
                clOrdId, TIMEOUT)).isNew();
    }

    /// Resting order can be cancelled.
    @Test
    void cancelOrder_cancelled() throws Exception {
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("50")
                .build());
        Message ack = orderEntryClient.awaitExecReport(
                clOrdId, TIMEOUT);
        assertThat(ack).isNew();

        String cancelId = uid();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId)
                .origClOrdId(clOrdId)
                .symbol("AAPL").side('1')
                .build());
        assertThat(orderEntryClient.awaitExecReport(
                cancelId, TIMEOUT))
                .hasExecType('4');
    }

    /// Two opposing limit orders cross and produce fills.
    @Test
    void fullMatch_producesFills() {
        client2 = additionalOrderEntryClient("TBCLIENT2");

        String buyId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("100").price("100")
                .build());

        Message sellFill = client2.awaitExecReportWithType(
                sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);

        Message buyFill = orderEntryClient
                .awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill)
                .isFill()
                .hasCumQty(new BigDecimal("100"))
                .hasLeavesQty(BigDecimal.ZERO);
    }

    /// Partial fill leaves residual quantity resting.
    @Test
    void partialMatch_leavesResidue() {
        client2 = additionalOrderEntryClient("TBCLIENT2");

        String buyId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("30").price("100")
                .build());

        Message sellFill = client2.awaitExecReportWithType(
                sellId, 'F', TIMEOUT);
        assertThat(sellFill)
                .isFill()
                .hasCumQty(new BigDecimal("30"))
                .hasLeavesQty(BigDecimal.ZERO);

        Message buyPartial = orderEntryClient
                .awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyPartial)
                .hasCumQty(new BigDecimal("30"))
                .hasLeavesQty(new BigDecimal("70"));
    }

    /// IOC order that finds no liquidity is cancelled.
    @Test
    void iocNoLiquidity_cancelled() {
        String clOrdId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('2').quantity("100").price("100")
                .timeInForce('3')
                .build());
        assertThat(orderEntryClient.awaitExecReportWithType(
                clOrdId, '4', TIMEOUT))
                .hasExecType('4');
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
