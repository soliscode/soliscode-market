package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;

/// System test: fill removes level from book, MarketDataSnapshotFullRefresh shows correct depth.
class MarketDataAfterFillSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private FixTestClient client2;

    @AfterEach
    void cleanupAdditionalClients() {
        if (client2 != null) {
            client2.stop();
            client2 = null;
        }
    }

    /// ST-019: CLIENT1 posts a sell 100@100. Subscribe to market data and confirm
    /// the ask level appears. CLIENT2 buys 100@100 to fully fill the sell.
    /// Await a snapshot showing the ask level is gone.
    @Test
    void snapshotUpdatesAfterFillRemovesLevel() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts a resting sell
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("100").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Subscribe and confirm the ask appears
        marketDataClient.subscribe("AAPL");
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("100"), new BigDecimal("100"));

        // CLIENT2 sends an aggressive buy that fills the resting sell
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());

        // Both sides receive fill reports
        Message buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill).isFill();

        Message sellFill = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellFill).isFill();

        // Snapshot should now show empty ask side
        Message updatedSnapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(updatedSnapshot).hasSymbol("AAPL").hasAskLevels(0);
    }

    /// Sell 200@100, buyer takes 100. Snapshot should show 100 remaining at the ask.
    @Test
    void partialFill_reducedQuantityInSnapshot() {
        client2 = additionalOrderEntryClient("CLIENT2");

        String sellId = UUID.randomUUID().toString().substring(0, 8);
        String buyId = UUID.randomUUID().toString().substring(0, 8);

        // CLIENT1 posts a resting sell for 200
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("AAPL").side('2').orderType('2')
                .quantity("200").price("100").build());
        orderEntryClient.awaitExecReport(sellId, TIMEOUT);

        // Subscribe and confirm the ask appears with size 200
        marketDataClient.subscribe("AAPL");
        marketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);

        // CLIENT2 buys only 100 — partial fill
        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("100").build());

        // CLIENT2 gets a fill for the full buy quantity
        Message buyFill = client2.awaitExecReportWithType(buyId, 'F', TIMEOUT);
        assertThat(buyFill).isFill()
                .hasCumQty(new BigDecimal("100"));

        // CLIENT1 gets a partial fill — 100 remaining
        Message sellPartial = orderEntryClient.awaitExecReportWithType(sellId, 'F', TIMEOUT);
        assertThat(sellPartial).isPartialFill()
                .hasLeavesQty(new BigDecimal("100"))
                .hasCumQty(new BigDecimal("100"));

        // Snapshot should now show ask at 100 with size 100
        Message snapshot = marketDataClient.awaitSnapshotWith("AAPL", 0, 1, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasAskLevels(1)
                .hasAskAtPrice(new BigDecimal("100"), new BigDecimal("100"));
    }
}
