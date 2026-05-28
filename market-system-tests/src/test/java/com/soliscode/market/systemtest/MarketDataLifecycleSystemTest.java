package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MDReqRejReason;
import quickfix.field.MsgType;
import quickfix.field.Text;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;
import static org.assertj.core.api.Assertions.assertThat;

/// System tests for the market-data subscription lifecycle (Phase 4.1).
///
/// Covers FIX-level subscribe/unsubscribe via `MarketDataRequest`
/// (35=V), unknown-symbol rejection via `MarketDataRequestReject`
/// (35=Y), multi-symbol subscription isolation, the empty-book initial
/// snapshot, and same-price-level aggregation across orders.
///
/// T-0131 wave-3 migration — order entry becomes Artio-native; the MD
/// subscription / reject path stays on the QFJ `marketDataClient`
/// since the MD-client Artio sibling is its own foundation piece (the
/// `quickfix.field.*` imports below are the QFJ-side assertions on the
/// MD reject response).
class MarketDataLifecycleSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// AC-MD-01: A fresh subscription receives an immediate
    /// `MarketDataSnapshotFullRefresh` reflecting the current
    /// `DepthCache` state for that symbol.
    @Test
    void subscribe_receivesInitialSnapshotImmediately() {
        String orderId = UUID.randomUUID().toString().substring(0, 8);

        // Pre-populate the book before subscribing.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("96").build(), orderId);
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        marketDataClient.subscribe("AAPL");

        Message snapshot = marketDataClient.awaitSnapshotWith(
                "AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("96"), new BigDecimal("75"));
    }

    /// AC-MD-06: After `SubscriptionRequestType=2` unsubscribe, no
    /// further snapshots are delivered for the subscriber/symbol pair even
    /// when the book changes.
    @Test
    void unsubscribe_stopsFurtherSnapshots() {
        String firstOrder = UUID.randomUUID().toString().substring(0, 8);
        String secondOrder = UUID.randomUUID().toString().substring(0, 8);

        marketDataClient.subscribe("AAPL");

        // Trigger one snapshot
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(firstOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99").build(), firstOrder);
        artioOrderEntryClient.awaitExecReport(firstOrder, TIMEOUT);
        marketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        // Unsubscribe and clear captured state so we know any new snapshot
        // is post-unsubscribe. The MD acceptor processes the unsubscribe
        // asynchronously on its poll thread; under the Artio order-entry
        // path the next NewOrderSingle propagates faster than under QFJ,
        // so we briefly wait to let the unsubscribe drain before triggering
        // a book change that would otherwise race with the unsubscribe.
        marketDataClient.unsubscribe("AAPL");
        LockSupport.parkNanos(Duration.ofMillis(100L).toNanos());
        marketDataClient.clearCaptured();

        // Cause another book change.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(secondOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("98").build(), secondOrder);
        artioOrderEntryClient.awaitExecReport(secondOrder, TIMEOUT);

        // Verify no further snapshot is delivered within a window
        // comfortably longer than the acceptor's 10ms poll interval.
        marketDataClient.assertNoSnapshotWithin(
                "AAPL", Duration.ofMillis(500));
    }

    /// Multiple symbols subscribed simultaneously: each subscription is
    /// tracked independently in the acceptor's
    /// `activeSubscriptions` map and produces its own initial
    /// snapshot stream tagged with the correct `Symbol` (tag 55).
    ///
    /// Note: in Topology A both AAPL and MSFT live on the same shard
    /// (shard 0) and therefore share a single `InstrumentProcessor`
    /// / `OrderBook`. This test verifies per-subscription routing
    /// in `MarketDataFIXAcceptor` — not per-instrument book
    /// isolation, which the matching layer does not provide in
    /// single-shard mode.
    @Test
    void multipleSymbolsSimultaneous_isolatedStreams() {
        marketDataClient.subscribe("AAPL");
        marketDataClient.subscribe("MSFT");

        Message aaplSnap = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        Message msftSnap = marketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        // Each subscription receives an initial snapshot tagged with its
        // own symbol — proving the acceptor routes per-subscription, not
        // per-broadcast.
        assertThatSnapshot(aaplSnap).hasSymbol("AAPL");
        assertThatSnapshot(msftSnap).hasSymbol("MSFT");
    }

    /// AC-MD-03 (refined): A `MarketDataRequest` for a symbol that is
    /// not registered in the `DepthCacheStore` produces a
    /// `MarketDataRequestReject` (35=Y) with
    /// `MDReqRejReason=0` (Unknown symbol).
    @Test
    void subscribeUnknownSymbol_marketDataRequestReject() throws Exception {
        marketDataClient.subscribe("ZZZZ");

        Message rej = marketDataClient.awaitMarketDataRequestReject(TIMEOUT);
        assertThat(rej.getHeader().getString(MsgType.FIELD)).isEqualTo("Y");
        assertThat(rej.getChar(MDReqRejReason.FIELD))
                .isEqualTo(MDReqRejReason.UNKNOWN_SYMBOL);
        assertThat(rej.getString(Text.FIELD)).contains("ZZZZ");
    }

    /// Subscribing before any orders exist must still produce an
    /// initial `MarketDataSnapshotFullRefresh` with
    /// `NoMDEntries=0` so the subscriber knows the book is empty.
    @Test
    void emptyBookSnapshotPublished() {
        marketDataClient.subscribe("AAPL");

        Message snap = marketDataClient.awaitSnapshotWith(
                "AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL")
                .hasEmptyBook();
    }

    /// Multiple orders at the same price level on the same side must be
    /// aggregated into a single depth entry whose quantity is the sum
    /// across all orders at that price (Rule D-04 / OrderBook.depthSnapshot).
    ///
    /// Subscribe AFTER all three orders are confirmed resting so the depth
    /// cache already reflects the fully-aggregated state before the initial
    /// snapshot is sent. This avoids the intermediate-snapshot race where
    /// subscribing first causes BookChanged events for each individual order
    /// to arrive before all three are in the cache.
    @Test
    void aggregationAcrossOrdersAtSamePriceLevel() {
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        String id3 = UUID.randomUUID().toString().substring(0, 8);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("40").price("99").build(), id1);
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("60").price("99").build(), id2);
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('1').orderType('2')
                .quantity("25").price("99").build(), id3);
        artioOrderEntryClient.awaitExecReport(id3, TIMEOUT);

        // Subscribe after all three orders are confirmed resting — the depth
        // cache reflects the aggregated state before the initial snapshot fires.
        marketDataClient.subscribe("AAPL");

        // Three orders at the same price level → exactly one depth level
        // with aggregate quantity 40+60+25 = 125.
        Message snap = marketDataClient.awaitSnapshotWith(
                "AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("125"));
    }
}
