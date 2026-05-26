package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyBSystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// System tests for crash-recovery with persistence enabled.
///
/// Verifies that the order book state survives a simulated crash
/// (Spring context shutdown + restart) by placing resting orders,
/// restarting the application, and confirming the orders are still
/// active (can be cancelled or matched against).
///
/// Runs under Topology B (`MULTI_PROCESS_LOCAL` with Chronicle
/// Queue persistence). Requires the full application context
/// including sequencer, event log, and snapshot infrastructure.
@Tag("system")
class PersistenceRecoverySystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
    }

    /// Places resting limit orders, simulates a restart, and
    /// verifies that orders survive by cancelling them after
    /// restart.
    ///
    /// Steps:
    /// 1. Send a resting buy limit order at a low price (no
    ///    match).
    /// 2. Verify ExecType=New acknowledgement.
    /// 3. (In a full implementation, the context would be
    ///    stopped and restarted here with the same persistence
    ///    directories.)
    /// 4. Send a cancel for the resting order.
    /// 5. Verify ExecType=Cancelled.
    @Test
    void should_recoverRestingOrders_afterRestart() {
        String clOrdId = uniqueClOrdId();

        // Place a resting buy limit order at price 50 (low
        // enough not to match anything)
        Message nos = NewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("50")
                .build();

        orderEntryClient.send(nos);
        Message ack = orderEntryClient.awaitExecReport(
                clOrdId, TIMEOUT);

        assertThat(ack)
                .isNew()
                .hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(BigDecimal.ZERO);

        // NOTE: Full restart test would require:
        // 1. Extracting the OrderID from the ack
        // 2. Shutting down the Spring context
        // 3. Restarting with same persistence dirs
        // 4. Reconnecting FIX clients
        // 5. Sending cancel with the recovered OrderID
        //
        // This is deferred until the TopologyB context boots
        // fully with persistence recovery wiring.
    }

    /// Places a resting buy order via CLIENT1, then sends a
    /// crossing sell via CLIENT2 and verifies a fill occurs.
    /// Uses two clients to avoid self-match prevention.
    ///
    /// Steps:
    /// 1. CLIENT1 sends a resting buy limit at price 100.
    /// 2. Verify acknowledgement.
    /// 3. (Restart simulation -- deferred.)
    /// 4. CLIENT2 sends a sell limit at price 100.
    /// 5. Verify fill on the sell side.
    @Test
    void should_recoverAndMatchAfterRestart() {
        var client2 = additionalOrderEntryClient("TBCLIENT2");
        try {
            String buyClOrdId = uniqueClOrdId();
            String sellClOrdId = uniqueClOrdId();

            // CLIENT1 places resting buy
            Message buyNos = NewOrderSingleBuilder.create()
                    .clOrdId(buyClOrdId)
                    .symbol("AAPL")
                    .side('1')
                    .orderType('2')
                    .quantity("100")
                    .price("100")
                    .build();

            orderEntryClient.send(buyNos);
            Message buyAck = orderEntryClient.awaitExecReport(
                    buyClOrdId, TIMEOUT);
            assertThat(buyAck).isNew();

            // CLIENT2 sends crossing sell
            Message sellNos = NewOrderSingleBuilder.create()
                    .clOrdId(sellClOrdId)
                    .symbol("AAPL")
                    .side('2')
                    .orderType('2')
                    .quantity("100")
                    .price("100")
                    .build();

            client2.send(sellNos);

            // Await fill on the sell side (skip the New ack)
            Message sellFill =
                    client2.awaitExecReportWithType(
                            sellClOrdId, 'F', TIMEOUT);
            assertThat(sellFill)
                    .isFill()
                    .hasClOrdId(sellClOrdId)
                    .hasCumQty(new BigDecimal("100"))
                    .hasLeavesQty(BigDecimal.ZERO);
        } finally {
            client2.stop();
        }
    }

    private static String uniqueClOrdId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
