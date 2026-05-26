package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015: Smoke tests for core order lifecycle on Topology C
/// (primary + relay split over Aeron IPC).
///
/// Mirrors `TopologyBSmokeTest` but runs against the
/// `topology-c-primary` / `topology-c-relay` profiles. Validates that the
/// fundamental order operations (new, cancel, match, IOC) traverse the
/// Aeron-backed primary↔relay split correctly.
///
/// **State independence.** Topology C does not call `TestResetService`
/// between tests (the service requires a `MarketDataFIXAcceptor` that
/// lives on the relay process, not the primary — see the
/// `TopologyCRelaySystemTest` `@BeforeEach` comment). Each test uses a
/// distinct price band so resting state from one test doesn't interact
/// with another's matching expectations.
@Tag("system")
class TopologyCSmokeTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    /// New limit order is acknowledged with ExecType=New.
    @Test
    void newOrder_acknowledged() {
        String clOrdId = uid();
        // Price 21 — low enough to not be hit by any other test's aggressors.
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("21")
                .build());
        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT)).isNew();
    }

    /// Resting order can be cancelled.
    @Test
    void cancelOrder_cancelled() throws Exception {
        String clOrdId = uid();
        // Price 22 — order cancels itself; chosen to not interact with other tests.
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("22")
                .build());
        Message ack = orderEntryClient.awaitExecReport(clOrdId, TIMEOUT);
        assertThat(ack).isNew();

        String cancelId = uid();
        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .clOrdId(cancelId)
                .origClOrdId(clOrdId)
                .symbol("MSFT").side('1')
                .build());
        assertThat(orderEntryClient.awaitExecReport(cancelId, TIMEOUT))
                .hasExecType('4');
    }

    /// Two opposing limit orders cross and produce fills.
    @Test
    void fullMatch_producesFills() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String buyId = uid();
        // Price 23 — distinct from other test prices so we don't accidentally
        // match against leftover resting state.
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("23")
                .build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("MSFT").side('2')
                .orderType('2').quantity("100").price("23")
                .build());

        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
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
        client2 = additionalOrderEntryClient("CCLIENT2");

        String buyId = uid();
        // Price 24 — distinct from full-match (23) and resting prices (21, 22).
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("24")
                .build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);

        String sellId = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("MSFT").side('2')
                .orderType('2').quantity("30").price("24")
                .build());

        Message sellFill = client2.awaitExecReportWithType(sellId, 'F', TIMEOUT);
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
        // Price 999 — high buy but no asks at any price ≤ 999 from other
        // tests (all other tests have buy-only resting state at low prices).
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("MSFT").side('2')
                .orderType('2').quantity("100").price("999")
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
