/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;
import static org.assertj.core.api.Assertions.assertThat;

/// System tests for the market-data subscription lifecycle (Phase 4.1).
///
/// Covers FIX-level subscribe/unsubscribe via `MarketDataRequest`
/// (35=V), unknown-symbol rejection via `MarketDataRequestReject`
/// (35=Y), multi-symbol subscription isolation, the empty-book initial
/// snapshot, and same-price-level aggregation across orders.
///
/// T-0131 MD-client wave — fully migrated onto `artioMarketDataClient`.
class MarketDataLifecycleSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// AC-MD-01: A fresh subscription receives an immediate
    /// `MarketDataSnapshotFullRefresh` reflecting the current
    /// `DepthCache` state for that symbol.
    @Test
    @DisplayName("subscribe receives initial snapshot immediately")
    void subscribeReceivesInitialSnapshotImmediately() {
        String orderId = UUID.randomUUID().toString().substring(0, 8);

        // Pre-populate the book before subscribing.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("96").build(), orderId);
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        artioMarketDataClient.subscribe("AAPL");

        FixView snapshot = artioMarketDataClient.awaitSnapshotWith(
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
    @DisplayName("unsubscribe stops further snapshots")
    void unsubscribeStopsFurtherSnapshots() {
        String firstOrder = UUID.randomUUID().toString().substring(0, 8);
        String secondOrder = UUID.randomUUID().toString().substring(0, 8);

        artioMarketDataClient.subscribe("AAPL");

        // Trigger one snapshot
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(firstOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("100").price("99").build(), firstOrder);
        artioOrderEntryClient.awaitExecReport(firstOrder, TIMEOUT);
        artioMarketDataClient.awaitSnapshotWith("AAPL", 1, 0, TIMEOUT);

        // Unsubscribe and clear captured state so we know any new snapshot
        // is post-unsubscribe. The MD acceptor processes the unsubscribe
        // asynchronously; the OE→matching→broadcaster→MD pipeline races
        // with that processing under either transport, so we briefly wait
        // to let the unsubscribe drain before triggering a book change.
        artioMarketDataClient.unsubscribe("AAPL");
        LockSupport.parkNanos(Duration.ofMillis(100L).toNanos());
        artioMarketDataClient.clearCaptured();

        // Cause another book change.
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(secondOrder).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("98").build(), secondOrder);
        artioOrderEntryClient.awaitExecReport(secondOrder, TIMEOUT);

        // Verify no further snapshot is delivered within a window
        // comfortably longer than the acceptor's 10ms poll interval.
        artioMarketDataClient.assertNoSnapshotWithin(
                "AAPL", Duration.ofMillis(500));
    }

    /// Multiple symbols subscribed simultaneously: each subscription is
    /// tracked independently in the acceptor's
    /// `activeSubscriptions` map and produces its own initial
    /// snapshot stream tagged with the correct `Symbol` (tag 55).
    @Test
    @DisplayName("multiple symbols simultaneous isolated streams")
    void multipleSymbolsSimultaneousIsolatedStreams() {
        artioMarketDataClient.subscribe("AAPL");
        artioMarketDataClient.subscribe("MSFT");

        FixView aaplSnap = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        FixView msftSnap = artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);

        // Each subscription receives an initial snapshot tagged with its
        // own symbol — proving the acceptor routes per-subscription, not
        // per-broadcast.
        assertThatSnapshot(aaplSnap).hasSymbol("AAPL");
        assertThatSnapshot(msftSnap).hasSymbol("MSFT");
    }

    /// T-0231: one `MarketDataRequest` naming two symbols subscribes the client to both. Each
    /// gets its initial snapshot, and a book change in either reaches the client. (Only the last
    /// symbol of the request used to be subscribed, with no reject.)
    @Test
    @DisplayName("one request naming two symbols subscribes both")
    void oneRequestNamingTwoSymbolsSubscribesBoth() {
        artioMarketDataClient.subscribeAll("AAPL", "MSFT");

        assertThatSnapshot(artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT)).hasSymbol("AAPL");
        assertThatSnapshot(artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT)).hasSymbol("MSFT");

        for (final String symbol : new String[] {"AAPL", "MSFT"}) {
            String id = UUID.randomUUID().toString().substring(0, 8);
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id).symbol(symbol).side('1').orderType('2')
                    .quantity("20").price("93").build(), id);
            artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
            assertThatSnapshot(artioMarketDataClient.awaitSnapshotWith(symbol, 1, 0, TIMEOUT))
                    .hasSymbol(symbol)
                    .hasBidAtPrice(new BigDecimal("93"), new BigDecimal("20"));
        }

        // One unsubscribe naming both stops both.
        artioMarketDataClient.unsubscribeAll("AAPL", "MSFT");
        artioMarketDataClient.clearCaptured();
        for (final String symbol : new String[] {"AAPL", "MSFT"}) {
            String id = UUID.randomUUID().toString().substring(0, 8);
            artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(id).symbol(symbol).side('1').orderType('2')
                    .quantity("20").price("92").build(), id);
            artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        }
        artioMarketDataClient.assertNoSnapshotWithin("AAPL", Duration.ofMillis(400));
        artioMarketDataClient.assertNoSnapshotWithin("MSFT", Duration.ofMillis(400));
    }

    /// T-0231: a request is all or nothing. One unknown symbol among known ones rejects the
    /// request, and the known ones are not subscribed.
    @Test
    @DisplayName("one request with an unknown symbol is rejected whole")
    void oneRequestWithAnUnknownSymbolIsRejectedWhole() {
        String reqId = artioMarketDataClient.subscribeAll("AAPL", "ZZZZ", "MSFT");

        FixView rej = artioMarketDataClient.awaitMarketDataRequestReject(TIMEOUT);
        assertThat(rej.getString(FixTags.MD_REQ_ID)).isEqualTo(reqId);
        assertThat(rej.getInt(FixTags.MD_REQ_REJ_REASON)).as("unknown symbol").isEqualTo(0);
        assertThat(rej.getString(FixTags.TEXT)).contains("ZZZZ");
        assertThat(artioMarketDataClient.awaitVenueProcessed(TIMEOUT)).isTrue();
        artioMarketDataClient.assertNoSnapshotWithin("AAPL", Duration.ofMillis(400));
        artioMarketDataClient.assertNoSnapshotWithin("MSFT", Duration.ofMillis(400));
    }

    /// T-0217: this venue runs without the incremental feed, so an incremental subscription
    /// (`MDUpdateType=1`) is rejected with `MDReqRejReason=6` (unsupported MDUpdateType), a
    /// single FIX 4.4 character. It used to be `99`, which FIX 4.4 does not define.
    @Test
    @DisplayName("subscribe incremental when the feed is off is rejected with reason 6")
    void subscribeIncrementalWhenTheFeedIsOffIsRejectedWithReason6() {
        artioMarketDataClient.subscribeIncremental("AAPL");

        FixView rej = artioMarketDataClient.awaitMarketDataRequestReject(TIMEOUT);
        assertThat(rej.msgType()).isEqualTo("Y");
        assertThat(rej.getString(FixTags.MD_REQ_REJ_REASON))
                .as("MDReqRejReason (281)").isEqualTo("6");
        assertThat(rej.getString(FixTags.TEXT)).contains("INCREMENTAL");
    }

    /// AC-MD-03 (refined): A `MarketDataRequest` for a symbol that is
    /// not registered in the `DepthCacheStore` produces a
    /// `MarketDataRequestReject` (35=Y) with
    /// `MDReqRejReason=0` (Unknown symbol).
    @Test
    @DisplayName("subscribe unknown symbol market data request reject")
    void subscribeUnknownSymbolMarketDataRequestReject() {
        artioMarketDataClient.subscribe("ZZZZ");

        FixView rej = artioMarketDataClient.awaitMarketDataRequestReject(TIMEOUT);
        assertThat(rej.msgType()).isEqualTo("Y");
        assertThat(rej.getInt(FixTags.MD_REQ_REJ_REASON))
                .as("MDReqRejReason should be 0 (Unknown symbol)")
                .isEqualTo(0);
        assertThat(rej.isSetField(FixTags.TEXT) ? rej.getString(FixTags.TEXT) : "")
                .contains("ZZZZ");
    }

    /// Subscribing before any orders exist must still produce an
    /// initial `MarketDataSnapshotFullRefresh` with
    /// `NoMDEntries=0` so the subscriber knows the book is empty.
    @Test
    void emptyBookSnapshotPublished() {
        artioMarketDataClient.subscribe("AAPL");

        FixView snap = artioMarketDataClient.awaitSnapshotWith(
                "AAPL", 0, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL")
                .hasEmptyBook();
    }

    /// Multiple orders at the same price level on the same side must be
    /// aggregated into a single depth entry whose quantity is the sum
    /// across all orders at that price.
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
        artioMarketDataClient.subscribe("AAPL");

        // Three orders at the same price level → exactly one depth level
        // with aggregate quantity 40+60+25 = 125.
        FixView snap = artioMarketDataClient.awaitSnapshotWith(
                "AAPL", 1, 0, TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("AAPL")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("125"));
    }
}
