/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;
import static org.assertj.core.api.Assertions.assertThat;

/// Topology C port of `MarketDataLifecycleSystemTest`.
///
/// Covers FIX-level incremental subscribe/unsubscribe via `MarketDataRequest`
/// (35=V, MDUpdateType=1), unknown-symbol rejection via
/// `MarketDataRequestReject` (35=Y), multi-symbol subscription isolation,
/// the empty-book initial snapshot, and same-price-level aggregation.
///
/// **Instrument-per-test isolation**: each test method uses a distinct
/// instrument symbol (NVDA, INTC, AMD/META, TSLA, JPM, ZZZZ). This avoids
/// cross-test relay cache pollution: `TestResetService.RESET` clears the
/// matching engine's book but does NOT emit relay frames, so the relay's
/// `DepthCacheStore` retains entries from previous test methods. Using a
/// fresh instrument per test ensures each method sees a clean relay cache.
///
/// T-0131 — transport migrated to Artio.
@Tag("system")
class TopologyCMarketDataLifecycleSystemTest extends TopologyCRelaySystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    /// AC-MD-01: a fresh incremental subscription receives an immediate
    /// 35=W from the relay cache reflecting the current book state.
    ///
    /// **T-0050 fix (race-free):** the pre-fix form sent the order, awaited
    /// the ER, then subscribed and awaited a snapshot — but `awaitExecReport`
    /// only proves OE-side delivery, NOT that the relay (a separate process
    /// in Topology C) has applied the corresponding `BookChanged` frame to
    /// its `DepthCacheStore`. Under parallel-fork CPU contention the snapshot
    /// could be served before the DELTA had been applied, returning empty.
    /// The fix subscribes first, drains the empty-book baseline, sends the
    /// order, and consumes the incremental refresh as deterministic proof
    /// the relay has applied the frame; then re-subscribes to obtain a
    /// fresh 35=W reflecting the now-populated cache.
    ///
    /// Uses NVDA (unique to this test method — clean relay cache guaranteed).
    @Test
    @DisplayName("subscribe receives initial snapshot immediately")
    void subscribeReceivesInitialSnapshotImmediately() {
        // Subscribe first; consume the empty-book baseline 35=W.
        artioMarketDataClient.subscribeIncremental("NVDA");
        artioMarketDataClient.awaitSnapshot("NVDA", TIMEOUT);

        String orderId = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("NVDA").side('1').orderType('2')
                .quantity("75").price("96").build());
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);
        artioMarketDataClient.awaitIncremental("NVDA", TIMEOUT);

        // Delta is now applied to the relay's DepthCacheStore.
        // Re-subscribe to receive a fresh snapshot reflecting the bid.
        artioMarketDataClient.unsubscribe("NVDA");
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("NVDA");
        FixView snapshot = artioMarketDataClient.awaitSnapshot("NVDA", TIMEOUT);
        assertThatSnapshot(snapshot)
                .hasSymbol("NVDA")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("96"), new BigDecimal("75"));
    }

    /// AC-MD-06: after `SubscriptionRequestType=2` unsubscribe, no further
    /// 35=X messages are delivered for the subscriber/symbol pair even when
    /// the book changes.
    ///
    /// Uses INTC (unique to this test method — clean relay cache guaranteed).
    @Test
    @DisplayName("unsubscribe stops further snapshots")
    void unsubscribeStopsFurtherSnapshots() {
        artioMarketDataClient.subscribeIncremental("INTC");
        artioMarketDataClient.awaitSnapshot("INTC", TIMEOUT); // drain initial baseline

        // Trigger one incremental update.
        String firstOrder = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(firstOrder).symbol("INTC").side('1').orderType('2')
                .quantity("100").price("99").build());
        artioOrderEntryClient.awaitExecReport(firstOrder, TIMEOUT);
        artioMarketDataClient.awaitIncremental("INTC", TIMEOUT); // consume the 35=X

        // Unsubscribe and clear captured state.
        artioMarketDataClient.unsubscribe("INTC");
        artioMarketDataClient.clearCaptured();

        // Cause another book change.
        String secondOrder = uid();
        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(secondOrder).symbol("INTC").side('1').orderType('2')
                .quantity("50").price("98").build());
        artioOrderEntryClient.awaitExecReport(secondOrder, TIMEOUT);

        // No 35=X should arrive after unsubscribe.
        artioMarketDataClient.assertNoIncrementalWithin("INTC", Duration.ofMillis(500));
    }

    /// Multiple symbols subscribed simultaneously: each subscription is
    /// tracked independently and produces its own initial 35=W tagged with
    /// the correct `Symbol` (tag 55).
    ///
    /// Uses AMD and META (unique to this test method — clean relay cache guaranteed).
    @Test
    @DisplayName("multiple symbols simultaneous isolated streams")
    void multipleSymbolsSimultaneousIsolatedStreams() {
        artioMarketDataClient.subscribeIncremental("AMD");
        artioMarketDataClient.subscribeIncremental("META");

        FixView amdSnap = artioMarketDataClient.awaitSnapshot("AMD", TIMEOUT);
        FixView metaSnap = artioMarketDataClient.awaitSnapshot("META", TIMEOUT);

        assertThatSnapshot(amdSnap).hasSymbol("AMD");
        assertThatSnapshot(metaSnap).hasSymbol("META");
    }

    /// AC-MD-03: a `MarketDataRequest` for an unknown symbol produces a
    /// `MarketDataRequestReject` (35=Y) with `MDReqRejReason=0`.
    @Test
    @DisplayName("subscribe unknown symbol market data request reject")
    void subscribeUnknownSymbolMarketDataRequestReject() throws Exception {
        artioMarketDataClient.subscribeIncremental("ZZZZ");

        FixView rej = artioMarketDataClient.awaitMarketDataRequestReject(TIMEOUT);
        assertThat(rej.getString(FixTags.MSG_TYPE)).isEqualTo("Y");
        // MDReqRejReason=0 (UNKNOWN_SYMBOL)
        assertThat(rej.getString(FixTags.MD_REQ_REJ_REASON)).isEqualTo("0");
        assertThat(rej.getString(FixTags.TEXT)).contains("ZZZZ");
    }

    /// Subscribing before any orders exist produces an initial 35=W with
    /// `NoMDEntries=0` — the subscriber learns the book is empty.
    ///
    /// Uses TSLA (unique to this test method — clean relay cache guaranteed).
    @Test
    void emptyBookSnapshotPublished() {
        artioMarketDataClient.subscribeIncremental("TSLA");
        FixView snap = artioMarketDataClient.awaitSnapshot("TSLA", TIMEOUT);
        assertThatSnapshot(snap).hasSymbol("TSLA").hasEmptyBook();
    }

    /// Multiple orders at the same price level on the same side must be
    /// aggregated into a single depth entry with the summed quantity.
    ///
    /// **T-0050 fix (race-free):** subscribe BEFORE the orders so that
    /// receiving each incremental refresh is deterministic proof the
    /// relay has applied that order's `BookChanged` frame to its
    /// `DepthCacheStore`. The pre-T-0050 form subscribed AFTER all
    /// orders + ERs and awaited a snapshot — but `awaitExecReport`
    /// only proves OE-side delivery, NOT that the relay (a separate
    /// process in Topology C) has applied the corresponding frame.
    /// Under parallel-fork CPU contention the snapshot could reflect
    /// only a subset of the 3 deltas, failing the aggregation
    /// assertion. After consuming all 3 incrementals we know the
    /// cache is fully updated; we then re-subscribe to obtain a
    /// fresh 35=W snapshot reflecting the aggregated state.
    ///
    /// Uses JPM (unique to this test method — clean relay cache guaranteed).
    @Test
    void aggregationAcrossOrdersAtSamePriceLevel() {
        String id1 = uid();
        String id2 = uid();
        String id3 = uid();

        // Subscribe first; consume the empty-book baseline 35=W.
        artioMarketDataClient.subscribeIncremental("JPM");
        artioMarketDataClient.awaitSnapshot("JPM", TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("JPM").side('1').orderType('2')
                .quantity("40").price("99").build());
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        artioMarketDataClient.awaitIncremental("JPM", TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("JPM").side('1').orderType('2')
                .quantity("60").price("99").build());
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        artioMarketDataClient.awaitIncremental("JPM", TIMEOUT);

        artioOrderEntryClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("JPM").side('1').orderType('2')
                .quantity("25").price("99").build());
        artioOrderEntryClient.awaitExecReport(id3, TIMEOUT);
        artioMarketDataClient.awaitIncremental("JPM", TIMEOUT);

        // All 3 deltas are now applied to the relay's DepthCacheStore.
        // Re-subscribe to receive a fresh snapshot of the aggregated state.
        artioMarketDataClient.unsubscribe("JPM");
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("JPM");
        FixView snap = artioMarketDataClient.awaitSnapshot("JPM", TIMEOUT);
        assertThatSnapshot(snap)
                .hasSymbol("JPM")
                .hasBidLevels(1)
                .hasAskLevels(0)
                .hasBidAtPrice(new BigDecimal("99"), new BigDecimal("125"));
    }

    private static String uid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
