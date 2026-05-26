package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.OrderCancelRequestBuilder;

import quickfix.Message;
import quickfix.field.MDEntryPx;
import quickfix.field.MDEntrySize;
import quickfix.field.MDEntryType;
import quickfix.field.MDUpdateAction;
import quickfix.field.NoMDEntries;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0015: Market-data depth tests on Topology C
/// (primary + relay split over Aeron IPC).
///
/// Mirrors `TopologyBMarketDataDepthSystemTest` but uses the production
/// topology-C wiring (`incremental.enabled: true`) — the engine emits
/// `BookDelta` → `35=X` incremental refreshes for routine book changes,
/// rather than full `BookChanged` → `35=W` snapshots. Each test asserts
/// on incremental refresh content (ADD action, side, price, size) which
/// is semantically equivalent to the `35=W` depth-level assertions in
/// the topology-A/B tests.
@Tag("system")
class TopologyCMarketDataDepthSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// Subscribe, rest a buy 100@99 — incremental refresh shows ADD bid 99/100.
    @Test
    void buyOrder_producesAddBidIncrementalRefresh() throws Exception {
        marketDataClient.subscribeIncremental("MSFT");
        marketDataClient.awaitSnapshot("MSFT", TIMEOUT);  // initial empty baseline

        String id = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("99").build());
        assertThat(orderEntryClient.awaitExecReport(id, TIMEOUT)).isNew().hasClOrdId(id);

        Message inc = marketDataClient.awaitIncremental("MSFT", TIMEOUT);
        assertThat(inc.getInt(NoMDEntries.FIELD)).isGreaterThanOrEqualTo(1);

        quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries entry =
                new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        inc.getGroup(1, entry);
        assertThat(entry.getChar(MDUpdateAction.FIELD)).isEqualTo('0');
        assertThat(entry.getChar(MDEntryType.FIELD)).isEqualTo(MDEntryType.BID);
        assertThat(entry.getDouble(MDEntryPx.FIELD)).isEqualTo(99.0);
        assertThat(entry.getDouble(MDEntrySize.FIELD)).isEqualTo(100.0);
    }

    /// Three buy orders at distinct prices — each produces its own ADD bid
    /// incremental refresh.
    @Test
    void multipleBuyOrders_eachProducesAddBidRefresh() throws Exception {
        marketDataClient.subscribeIncremental("MSFT");
        marketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        String id1 = uid(), id2 = uid(), id3 = uid();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("87").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);
        assertIncrementalAdd(MDEntryType.BID, 87.0, 100.0);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("MSFT").side('1')
                .orderType('2').quantity("200").price("88").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);
        assertIncrementalAdd(MDEntryType.BID, 88.0, 200.0);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("MSFT").side('1')
                .orderType('2').quantity("150").price("89").build());
        orderEntryClient.awaitExecReport(id3, TIMEOUT);
        assertIncrementalAdd(MDEntryType.BID, 89.0, 150.0);
    }

    /// Rest then cancel — first an ADD then a DELETE incremental refresh.
    @Test
    void cancelledOrder_producesDeleteIncrementalRefresh() throws Exception {
        marketDataClient.subscribeIncremental("MSFT");
        marketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        String orderId = uid(), cancelId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("65").build());
        orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        assertIncrementalAdd(MDEntryType.BID, 65.0, 100.0);

        orderEntryClient.send(OrderCancelRequestBuilder.create()
                .origClOrdId(orderId).clOrdId(cancelId).symbol("MSFT").side('1').build());
        orderEntryClient.awaitExecReportWithType(cancelId, '4', TIMEOUT);

        Message inc = marketDataClient.awaitIncremental("MSFT", TIMEOUT);
        quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries entry =
                new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        inc.getGroup(1, entry);
        assertThat(entry.getChar(MDUpdateAction.FIELD))
                .as("DELETE action when level cleared")
                .isEqualTo('2');
        assertThat(entry.getChar(MDEntryType.FIELD)).isEqualTo(MDEntryType.BID);
        assertThat(entry.getDouble(MDEntryPx.FIELD)).isEqualTo(65.0);
    }

    /// Resting bid and ask from two sessions — each produces an ADD on its
    /// respective side.
    @Test
    void bidAndAskFromTwoSessions_eachProducesAddRefresh() throws Exception {
        FixTestClient client2 = additionalOrderEntryClient("CCLIENT2");
        marketDataClient.subscribeIncremental("MSFT");
        marketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        String buyId = uid(), sellId = uid();

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(buyId).symbol("MSFT").side('1')
                .orderType('2').quantity("100").price("75").build());
        orderEntryClient.awaitExecReport(buyId, TIMEOUT);
        assertIncrementalAdd(MDEntryType.BID, 75.0, 100.0);

        client2.send(NewOrderSingleBuilder.create()
                .clOrdId(sellId).symbol("MSFT").side('2')
                .orderType('2').quantity("100").price("125").build());
        client2.awaitExecReport(sellId, TIMEOUT);
        assertIncrementalAdd(MDEntryType.OFFER, 125.0, 100.0);
    }

    private void assertIncrementalAdd(final char expectedSide, final double expectedPx, final double expectedSize)
            throws Exception {
        Message inc = marketDataClient.awaitIncremental("MSFT", TIMEOUT);
        assertThat(inc.getInt(NoMDEntries.FIELD)).isGreaterThanOrEqualTo(1);
        quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries entry =
                new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        inc.getGroup(1, entry);
        assertThat(entry.getChar(MDUpdateAction.FIELD)).as("ADD action").isEqualTo('0');
        assertThat(entry.getChar(MDEntryType.FIELD)).isEqualTo(expectedSide);
        assertThat(entry.getDouble(MDEntryPx.FIELD)).isEqualTo(expectedPx);
        assertThat(entry.getDouble(MDEntrySize.FIELD)).isEqualTo(expectedSize);
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
