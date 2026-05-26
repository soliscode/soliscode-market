package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyCRelaySystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MDReqRejReason;
import quickfix.field.MsgType;
import quickfix.field.Text;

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
    void subscribe_receivesInitialSnapshotImmediately() {
        // Subscribe first; consume the empty-book baseline 35=W.
        marketDataClient.subscribeIncremental("NVDA");
        marketDataClient.awaitSnapshot("NVDA", TIMEOUT);

        String orderId = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("NVDA").side('1').orderType('2')
                .quantity("75").price("96").build());
        orderEntryClient.awaitExecReport(orderId, TIMEOUT);
        marketDataClient.awaitIncremental("NVDA", TIMEOUT);

        // Delta is now applied to the relay's DepthCacheStore.
        // Re-subscribe to receive a fresh snapshot reflecting the bid.
        marketDataClient.unsubscribe("NVDA");
        marketDataClient.clearCaptured();
        marketDataClient.subscribeIncremental("NVDA");
        Message snapshot = marketDataClient.awaitSnapshot("NVDA", TIMEOUT);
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
    void unsubscribe_stopsFurtherSnapshots() {
        marketDataClient.subscribeIncremental("INTC");
        marketDataClient.awaitSnapshot("INTC", TIMEOUT); // drain initial baseline

        // Trigger one incremental update.
        String firstOrder = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(firstOrder).symbol("INTC").side('1').orderType('2')
                .quantity("100").price("99").build());
        orderEntryClient.awaitExecReport(firstOrder, TIMEOUT);
        marketDataClient.awaitIncremental("INTC", TIMEOUT); // consume the 35=X

        // Unsubscribe and clear captured state.
        marketDataClient.unsubscribe("INTC");
        marketDataClient.clearCaptured();

        // Cause another book change.
        String secondOrder = uid();
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(secondOrder).symbol("INTC").side('1').orderType('2')
                .quantity("50").price("98").build());
        orderEntryClient.awaitExecReport(secondOrder, TIMEOUT);

        // No 35=X should arrive after unsubscribe.
        marketDataClient.assertNoIncrementalWithin("INTC", Duration.ofMillis(500));
    }

    /// Multiple symbols subscribed simultaneously: each subscription is
    /// tracked independently and produces its own initial 35=W tagged with
    /// the correct `Symbol` (tag 55).
    ///
    /// Uses AMD and META (unique to this test method — clean relay cache guaranteed).
    @Test
    void multipleSymbolsSimultaneous_isolatedStreams() {
        marketDataClient.subscribeIncremental("AMD");
        marketDataClient.subscribeIncremental("META");

        Message amdSnap = marketDataClient.awaitSnapshot("AMD", TIMEOUT);
        Message metaSnap = marketDataClient.awaitSnapshot("META", TIMEOUT);

        assertThatSnapshot(amdSnap).hasSymbol("AMD");
        assertThatSnapshot(metaSnap).hasSymbol("META");
    }

    /// AC-MD-03: a `MarketDataRequest` for an unknown symbol produces a
    /// `MarketDataRequestReject` (35=Y) with `MDReqRejReason=0`.
    @Test
    void subscribeUnknownSymbol_marketDataRequestReject() throws Exception {
        marketDataClient.subscribeIncremental("ZZZZ");

        Message rej = marketDataClient.awaitMarketDataRequestReject(TIMEOUT);
        assertThat(rej.getHeader().getString(MsgType.FIELD)).isEqualTo("Y");
        assertThat(rej.getChar(MDReqRejReason.FIELD))
                .isEqualTo(MDReqRejReason.UNKNOWN_SYMBOL);
        assertThat(rej.getString(Text.FIELD)).contains("ZZZZ");
    }

    /// Subscribing before any orders exist produces an initial 35=W with
    /// `NoMDEntries=0` — the subscriber learns the book is empty.
    ///
    /// Uses TSLA (unique to this test method — clean relay cache guaranteed).
    @Test
    void emptyBookSnapshotPublished() {
        marketDataClient.subscribeIncremental("TSLA");
        Message snap = marketDataClient.awaitSnapshot("TSLA", TIMEOUT);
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
        marketDataClient.subscribeIncremental("JPM");
        marketDataClient.awaitSnapshot("JPM", TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("JPM").side('1').orderType('2')
                .quantity("40").price("99").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);
        marketDataClient.awaitIncremental("JPM", TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("JPM").side('1').orderType('2')
                .quantity("60").price("99").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);
        marketDataClient.awaitIncremental("JPM", TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("JPM").side('1').orderType('2')
                .quantity("25").price("99").build());
        orderEntryClient.awaitExecReport(id3, TIMEOUT);
        marketDataClient.awaitIncremental("JPM", TIMEOUT);

        // All 3 deltas are now applied to the relay's DepthCacheStore.
        // Re-subscribe to receive a fresh snapshot of the aggregated state.
        marketDataClient.unsubscribe("JPM");
        marketDataClient.clearCaptured();
        marketDataClient.subscribeIncremental("JPM");
        Message snap = marketDataClient.awaitSnapshot("JPM", TIMEOUT);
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
