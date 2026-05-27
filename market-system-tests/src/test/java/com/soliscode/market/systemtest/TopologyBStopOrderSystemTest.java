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

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// Stop order scenarios on Topology B (Chronicle Queue transport, persistence enabled).
///
/// Mirrors `StopOrderSystemTest` to verify StopPx encoding and stop-list
/// trigger logic survive SBE serialization through Chronicle Queue.
@Tag("system")
class TopologyBStopOrderSystemTest extends TopologyBSystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private FixTestClient client2;

    @BeforeEach
    void resetState() {
        orderEntryClient.clearCaptured();
        marketDataClient.clearCaptured();
    }

    @AfterEach
    void stopAdditionalClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// Stop-limit buy is accepted and held in stop list — not visible in the order book.
    @Test
    void stopOrderAcceptedNotInBook() {
        String clOrdId = uid();

        marketDataClient.subscribe("AAPL");

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1')
                .orderType('4').quantity("100").price("101")
                .stopPx(new BigDecimal("101")).build());

        assertThat(orderEntryClient.awaitExecReport(clOrdId, TIMEOUT))
                .isNew().hasClOrdId(clOrdId)
                .hasLeavesQty(new BigDecimal("100")).hasCumQty(BigDecimal.ZERO);

        // Place a visible sell so the snapshot has content
        String sellId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2')
                .orderType('2').quantity("50").price("105").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Stop order must NOT appear as a bid level
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(0).hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("105"), new BigDecimal("50"));
    }

    /// Stop-limit buy triggers when the last trade price reaches the stop price.
    /// The stop order receives a second ExecType=New ('0') on promotion.
    ///
    /// Sequence: submit stop (StopPx=101, Price=102), trade at 100 (below stop),
    /// trade at 101 (equals stop) → stop fires.
    @Test
    void stopOrderTwoNewReportsOnTrigger() {
        client2 = additionalOrderEntryClient("TBCLIENT2");

        String stopId = uid();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(stopId).symbol("AAPL").side('1')
                .orderType('4').quantity("100").price("102")
                .stopPx(new BigDecimal("101")).build());
        assertThat(orderEntryClient.awaitExecReport(stopId, TIMEOUT)).isNew();

        // Trade at 100 — below stop, must not trigger
        String sell1 = uid(), buy1 = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sell1).symbol("AAPL").side('2')
                .orderType('2').quantity("10").price("100").build());
        client2.awaitExecReport(sell1, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buy1).symbol("AAPL").side('1')
                .orderType('2').quantity("10").price("100").build());
        assertThat(orderEntryClient.awaitExecReportWithType(buy1, 'F', TIMEOUT)).isFill();

        // Trade at 101 — equals stop, must trigger
        String sell2 = uid(), buy2 = uid();
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sell2).symbol("AAPL").side('2')
                .orderType('2').quantity("10").price("101").build());
        client2.awaitExecReport(sell2, TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buy2).symbol("AAPL").side('1')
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
