package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0015: Stop order scenarios on Topology C
/// (primary + relay split over Aeron IPC).
///
/// Mirrors `TopologyBStopOrderSystemTest`. Verifies StopPx encoding and
/// stop-list trigger logic survive SBE serialization through the
/// Aeron-backed primary↔relay path.
@Tag("system")
class TopologyCStopOrderSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private FixTestClient client2;

    /// Stop-limit buy is accepted and held in stop list — not visible in the
    /// order book. After T-0023's `TestResetService` runs in `@BeforeEach`,
    /// the matching engine's previous-state baseline is reset
    /// (`previousBidDepth = -1`), so the first BookChanged emission for any
    /// instrument falls back to a snapshot (`35=W`) rather than a delta
    /// (`35=X`). The test asserts the visible sell @ 105 produces a
    /// post-reset snapshot showing the ASK level — the stop @ 101 must NOT
    /// appear as a bid level.
    @Test
    void stopOrderAcceptedNotInBook() throws Exception {
        marketDataClient.subscribeIncremental("GOOG");
        marketDataClient.awaitSnapshot("GOOG", TIMEOUT);  // initial empty baseline

        String stopId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(stopId).symbol("GOOG").side('1')
                .orderType('4').quantity("100").price("101")
                .stopPx(new BigDecimal("101")).build());
        assertThat(orderEntryClient.awaitExecReport(stopId, TIMEOUT))
                .isNew().hasClOrdId(stopId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);

        // Place a visible sell @ 105. Post-reset the engine emits a
        // snapshot (35=W) for the first book change rather than a delta.
        String sellId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("GOOG").side('2')
                .orderType('2').quantity("50").price("105").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        Message snap = marketDataClient.awaitSnapshotWith("GOOG", 0, 1, TIMEOUT);
        com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot(snap)
                .hasSymbol("GOOG")
                .hasBidLevels(0)  // stop @ 101 must NOT appear as a bid
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("50"));
    }

    /// Stop-limit buy triggers when the last trade price reaches the stop price.
    /// The stop order receives a second ExecType=New ('0') on promotion.
    ///
    /// Sequence: submit stop (StopPx=101, Price=102), trade at 100 (below stop),
    /// trade at 101 (equals stop) → stop fires.
    @Test
    void stopOrderTwoNewReportsOnTrigger() {
        client2 = additionalOrderEntryClient("CCLIENT2");

        String stopId = uid();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(stopId).symbol("GOOG").side('1')
                .orderType('4').quantity("100").price("102")
                .stopPx(new BigDecimal("101")).build());
        assertThat(orderEntryClient.awaitExecReport(stopId, TIMEOUT)).isNew();

        // Trade at 100 — below stop, must not trigger
        String sell1 = uid(), buy1 = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sell1).symbol("GOOG").side('2')
                .orderType('2').quantity("10").price("100").build());
        client2.awaitExecReport(sell1, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buy1).symbol("GOOG").side('1')
                .orderType('2').quantity("10").price("100").build());
        assertThat(orderEntryClient.awaitExecReportWithType(buy1, 'F', TIMEOUT)).isFill();

        // Trade at 101 — equals stop, must trigger
        String sell2 = uid(), buy2 = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sell2).symbol("GOOG").side('2')
                .orderType('2').quantity("10").price("101").build());
        client2.awaitExecReport(sell2, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buy2).symbol("GOOG").side('1')
                .orderType('2').quantity("10").price("101").build());
        assertThat(orderEntryClient.awaitExecReportWithType(buy2, 'F', TIMEOUT)).isFill();

        // Stop order is now promoted — second ExecType=New for the original stop clOrdId
        assertThat(orderEntryClient.awaitExecReportWithType(stopId, '0', TIMEOUT))
                .isNew().hasClOrdId(stopId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
