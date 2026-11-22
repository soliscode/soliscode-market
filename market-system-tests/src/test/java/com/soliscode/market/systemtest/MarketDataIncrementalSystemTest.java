/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThatIncremental;
import static com.soliscode.market.test.assertion.MarketAssertions.assertThatSnapshot;
import static org.assertj.core.api.Assertions.assertThat;

/// Topology A integration tests for Feature 026 — incremental market data.
///
/// Exercises the end-to-end path from FIX `MarketDataRequest (35=V,
/// MDUpdateType=1)` through `InstrumentProcessor` `BookDelta` emission,
/// `MarketDataFIXAcceptor` 35=X delivery, and `DepthCacheEntry.applyDelta`.
///
/// Covers the integration variants of AC-IMD-01, AC-IMD-02, AC-IMD-07,
/// AC-IMD-11, and the re-subscribe / replace-existing portion of AC-IMD-15.
///
/// T-0131 — transport migrated to Artio. Tests use `artioOrderEntryClient`
/// + `artioMarketDataClient` from the shared variant base. Per-entry
/// inspection of the `NoMDEntries` group on `35=X` messages goes through
/// the new `FixViewMarketDataIncrementalAssert` helper which scans the
/// raw FIX wire bytes for `279`/`269`/`270`/`271`, replacing the QFJ
/// `MarketDataIncrementalRefresh.NoMDEntries` group-walker.
class MarketDataIncrementalSystemTest extends IncrementalTopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final int AAPL_ID = 1;

    @Autowired
    private TradingScheduler scheduler;

    // T-0048: the per-test `@AfterEach` that called
    // `scheduler.transition(AAPL_ID, CONTINUOUS, NONE)` is gone.
    // `TestResetService.resetAll()` (run in the base @BeforeEach)
    // now bounces every instrument back to CONTINUOUS / NONE via
    // `TradingScheduler.transitionAll(...)`, which mirrors to the
    // session-layer trading-state cache. The `scheduler` field is
    // still injected for tests that DRIVE state transitions.

    /// AC-IMD-01 + AC-IMD-02 (integration): incremental subscribe delivers
    /// an initial 35=W baseline, and a subsequent book-changing operation
    /// produces a 35=X with `RptSeq` strictly greater than the baseline.
    @Test
    @DisplayName("incremental subscribe receives initial snapshot then incremental refresh")
    void incrementalSubscribeReceivesInitialSnapshotThenIncrementalRefresh()
            throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");

        // Initial 35=W (Rule IMD-04).
        FixView snap = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(snap.getString(FixTags.MSG_TYPE)).isEqualTo("W");
        assertThat(snap.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        long baselineSeq = snap.isSetField(FixTags.RPT_SEQ)
                ? snap.getInt(FixTags.RPT_SEQ) : 0L;

        // Submit a limit order — book change generates a BookDelta.
        String orderId = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(orderId, "AAPL", '1', "75", "96"));
        artioOrderEntryClient.awaitExecReport(orderId, TIMEOUT);

        // AC-IMD-02: 35=X with RptSeq > baselineSeq.
        FixView inc = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getString(FixTags.MSG_TYPE)).isEqualTo("X");
        assertThat(inc.getInt(FixTags.RPT_SEQ)).isGreaterThan((int) baselineSeq);

        // Inspect the entry: ADD on the bid side at 96.0 / 75.
        assertThatIncremental(inc).hasAddBidAt(new BigDecimal("96"), new BigDecimal("75"));
    }

    /// AC-IMD-11 (integration) + AC-IMD-15 idempotency: `DepthCache` is kept
    /// current by every delta, so re-subscribing receives a snapshot
    /// reflecting the latest book state.
    @Test
    @DisplayName("resubscribe receives fresh snapshot reflecting current book")
    void resubscribeReceivesFreshSnapshotReflectingCurrentBook()
            throws Exception {
        artioMarketDataClient.subscribeIncremental("MSFT");
        artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);  // initial baseline

        // Build a small book via two orders — each produces a delta.
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id1, "MSFT", '1', "40", "100"));
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        artioMarketDataClient.awaitIncremental("MSFT", TIMEOUT);

        artioOrderEntryClient.send(limitOrder(id2, "MSFT", '1', "60", "99"));
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        artioMarketDataClient.awaitIncremental("MSFT", TIMEOUT);

        // Re-subscribe (Rule IMD-15). Acceptor replaces the existing
        // subscription and delivers a fresh initial 35=W stamped with the
        // latest sequence.
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("MSFT");

        FixView fresh = artioMarketDataClient.awaitSnapshot("MSFT", TIMEOUT);
        assertThat(fresh.getString(FixTags.MSG_TYPE)).isEqualTo("W");
        // Two bid levels (100, 99) — DepthCache reflects both deltas.
        assertThatSnapshot(fresh)
                .hasSymbol("MSFT")
                .hasBidAtPrice(new BigDecimal("100"), new BigDecimal("40"))
                .hasBidAtPrice(new BigDecimal("99"),  new BigDecimal("60"));
    }

    /// AC-IMD-07 (integration variant): the second incremental subscribe
    /// for the same `(session, symbol)` pair replaces the first and the
    /// new `MDReqID` flows through to subsequent 35=X messages.
    @Test
    @DisplayName("resubscribe subsequent delta carries new MD req id")
    void resubscribeSubsequentDeltaCarriesNewMDReqId() throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);

        // Trigger one delta on the original subscription.
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id1, "AAPL", '1', "10", "95"));
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        FixView firstX = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        String firstReqId = firstX.getString(FixTags.MD_REQ_ID);

        // Re-subscribe (Rule IMD-15) — new MDReqID; old subscription
        // replaced. Capture the fresh initial snapshot's MDReqID.
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("AAPL");
        FixView fresh = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        String secondReqId = fresh.getString(FixTags.MD_REQ_ID);
        assertThat(secondReqId).isNotEqualTo(firstReqId);

        // Subsequent delta echoes the NEW MDReqID, confirming the old
        // subscription is no longer active.
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id2, "AAPL", '1', "20", "94"));
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        FixView inc = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getString(FixTags.MD_REQ_ID)).isEqualTo(secondReqId);
    }

    /// AC-IMD-09: subscriber detects a gap (`RptSeq` not contiguous with the
    /// last `35=X`/`35=W` for the instrument) and re-subscribes with
    /// `MDUpdateType=1`; receives a fresh `35=W` baseline stamped with the
    /// current sequence, then resumes the `35=X` stream with contiguous
    /// `RptSeq` values and no server-side replay of missed deltas.
    ///
    /// Rule IMD-06 says gap detection is the subscriber's responsibility; the
    /// server's role is to honour a fresh incremental re-subscribe by
    /// cancelling the prior entry and delivering a new initial snapshot.
    /// This test drives exactly that recovery sequence and asserts:
    ///
    /// - the re-subscribe's 35=W carries an `RptSeq` strictly greater than
    ///   the seq of the last pre-gap delta (the book advanced during the
    ///   "missed" window);
    /// - the first post-recovery 35=X has `RptSeq` exactly `snapshotSeq + 1`;
    /// - no extra 35=X for the missed seq values arrives (no replay).
    @Test
    @DisplayName("gap detected resubscribe delivers fresh snapshot then contiguous delta stream")
    void gapDetectedResubscribeDeliversFreshSnapshotThenContiguousDeltaStream()
            throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");
        FixView baseline = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(baseline.getString(FixTags.MSG_TYPE)).isEqualTo("W");

        // Pre-gap delta — this is the last 35=X the subscriber saw before
        // the (simulated) gap. Capture its seq.
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id1, "AAPL", '1', "30", "98"));
        artioOrderEntryClient.awaitExecReport(id1, TIMEOUT);
        FixView preGapDelta = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int lastSeenSeq = preGapDelta.getInt(FixTags.RPT_SEQ);

        // Simulated gap: a second book change advances the server's
        // per-instrument sequence, but the subscriber notionally "missed"
        // this 35=X. From the subscriber's perspective, when it next polls
        // it sees an RptSeq that is not `lastSeenSeq + 1`, detects the gap,
        // and re-subscribes. We model the miss by consuming (but ignoring)
        // the 35=X here.
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id2, "AAPL", '1', "40", "97"));
        artioOrderEntryClient.awaitExecReport(id2, TIMEOUT);
        FixView missedDelta = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int missedSeq = missedDelta.getInt(FixTags.RPT_SEQ);
        assertThat(missedSeq).isEqualTo(lastSeenSeq + 1);

        // Gap recovery: re-subscribe with MDUpdateType=1 (Rule IMD-06).
        // Clear captured state first so we can assert the exact set of
        // messages delivered after the re-subscribe.
        artioMarketDataClient.clearCaptured();
        artioMarketDataClient.subscribeIncremental("AAPL");

        // Fresh 35=W baseline reflects current book state with an RptSeq
        // at least as high as the last applied delta. No server-side
        // replay — the subscriber's "missed" 35=X is not re-delivered.
        FixView recovered = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(recovered.getString(FixTags.MSG_TYPE)).isEqualTo("W");
        assertThat(recovered.getString(FixTags.SYMBOL)).isEqualTo("AAPL");
        int snapshotSeq = recovered.getInt(FixTags.RPT_SEQ);
        assertThat(snapshotSeq).isGreaterThanOrEqualTo(missedSeq);

        // Re-subscribe does not trigger replay; no 35=X should have been
        // delivered in the same pass as the fresh 35=W.
        artioMarketDataClient.assertNoIncrementalWithin("AAPL",
                Duration.ofMillis(200));

        // Subsequent book-changing operation produces a 35=X with RptSeq
        // contiguous with the recovered snapshot's seq — the incremental
        // stream has resumed cleanly.
        String id3 = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id3, "AAPL", '1', "50", "96"));
        artioOrderEntryClient.awaitExecReport(id3, TIMEOUT);
        FixView resumed = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(resumed.getString(FixTags.MSG_TYPE)).isEqualTo("X");
        assertThat(resumed.getInt(FixTags.RPT_SEQ)).isEqualTo(snapshotSeq + 1);
    }

    /// AC-IMD-19: during the `PRE_OPEN` collection phase, a limit order
    /// submission produces a `BookDelta` with `ADD` action (Rule IMD-10).
    /// The incremental subscriber receives a `35=X` with `MDUpdateAction=0
    /// (New)`, correct side, price, and quantity.
    ///
    /// Rule IMD-10 states that `BookDelta` events are emitted normally
    /// during auction collection phases — no special handling is applied.
    /// This test drives AAPL into PRE_OPEN via `TradingScheduler`, subscribes
    /// incremental, submits a limit order, and asserts the delta semantics.
    @Test
    @DisplayName("pre open limit order produces incremental refresh with add action")
    void preOpenLimitOrderProducesIncrementalRefreshWithAddAction()
            throws Exception {
        // Transition AAPL into PRE_OPEN. `TradingScheduler.triggerPreOpen`
        // is the same direct-invocation hook AuctionLifecycleSystemTest uses
        // (decision Q4c — no wall-clock timing).
        scheduler.triggerPreOpen(AAPL_ID);

        artioMarketDataClient.subscribeIncremental("AAPL");
        FixView baseline = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(baseline.getString(FixTags.MSG_TYPE)).isEqualTo("W");

        // Limit order during PRE_OPEN: ExecReport acks it as accepted (150=0).
        String id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id, "AAPL", '1', "42", "97"));
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);

        // 35=X arrives with exactly one entry: ADD / bid / 97.0 / 42.
        FixView inc = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getString(FixTags.MSG_TYPE)).isEqualTo("X");
        assertThatIncremental(inc)
                .hasEntryCount(1)
                .hasAddBidAt(new BigDecimal("97"), new BigDecimal("42"));
    }

    // AC-IMD-18 (auction uncross produces MODIFY/DELETE deltas per level)
    // is not exercised here — the matching engine in this codebase matches
    // contra-side orders immediately on submission regardless of trading
    // state, so by the time `InstrumentProcessor.handleStateTransition`
    // runs the uncross branch, the book has already cleared from the
    // submission-time matching and `AuctionManager.runAuction` reports
    // `hasCrossing=false`. The post-uncross `emitBookChangedIfNeeded` call
    // added in production code is defensive for a future auction-aware
    // matching refactor that would queue orders during COLLECTING rather
    // than matching them immediately. Until that refactor lands AC-IMD-18
    // remains documented as deferred in progress.md; the MODIFY/DELETE
    // delta encoding itself is unit-covered by `MutableBookDeltaTest` and
    // `DepthCacheEntryApplyDeltaTest` (AC-IMD-04 / AC-IMD-05).

    /// AC-IMD-16: HALTED transition broadcasts a single `35=W` with the
    /// current (non-empty) book state to all subscribers — snapshot and
    /// incremental alike (Rule IMD-10). The incremental subscriber's
    /// `RptSeq` advances by 1 relative to the last pre-halt delta.
    ///
    /// Flow:
    ///
    /// 1. Incremental subscribe → 35=W baseline.
    /// 2. Submit a limit order under CONTINUOUS → 35=X ADD at some
    ///    `lastSeenSeq`.
    /// 3. Transition to HALTED.
    /// 4. Assert a 35=W arrives at the incremental subscriber reflecting
    ///    the (frozen) book state, with `RptSeq = lastSeenSeq + 1` — the
    ///    halt produces exactly one sequence-number advance.
    /// 5. Assert the 35=W carries the resting bid (the book is non-empty).
    /// 6. Assert no 35=X arrives afterwards (no further deltas while halted).
    @Test
    @DisplayName("halted transition broadcasts single snapshot to incremental subscriber")
    void haltedTransitionBroadcastsSingleSnapshotToIncrementalSubscriber()
            throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT); // initial baseline

        // Establish a non-empty book with one order under CONTINUOUS.
        String id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id, "AAPL", '1', "55", "93"));
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        FixView preHaltDelta = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int lastSeenSeq = preHaltDelta.getInt(FixTags.RPT_SEQ);

        // Trigger the HALTED transition via the scheduler hook. Rule IMD-10
        // mandates a `35=W` snapshot broadcast to every subscriber on entry.
        scheduler.transition(AAPL_ID, TradingState.HALTED, AuctionSubPhase.NONE);

        FixView haltSnap = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(haltSnap.getString(FixTags.MSG_TYPE)).isEqualTo("W");
        assertThat(haltSnap.getInt(FixTags.RPT_SEQ))
                .as("HALTED 35=W advances RptSeq by exactly 1")
                .isEqualTo(lastSeenSeq + 1);

        // The snapshot reflects the frozen book (one bid at 93 / 55).
        assertThatSnapshot(haltSnap)
                .hasSymbol("AAPL")
                .hasBidAtPrice(new BigDecimal("93"), new BigDecimal("55"));

        // No further deltas while halted. Short window is sufficient — the
        // acceptor polls every 10 ms.
        artioMarketDataClient.assertNoIncrementalWithin("AAPL",
                Duration.ofMillis(200));
    }

    /// AC-IMD-17: end-of-day cancellation broadcasts a `35=W` with zero bid
    /// and ask levels to every subscriber (Rule IMD-09); `RptSeq` advances
    /// to the sequence number of the clearing event.
    ///
    /// `TradingScheduler.runEndOfDayReset()` sends a `CANCEL_ALL_DAY`
    /// matching command (Feature 029) and then transitions all instruments
    /// to `PRE_OPEN`. Only the `CANCEL_ALL_DAY` step clears the book; the
    /// state transition is non-book-changing. The test:
    ///
    /// 1. Subscribes incremental.
    /// 2. Submits a DAY limit order → 35=X ADD at `lastSeenSeq`.
    /// 3. Calls `scheduler.runEndOfDayReset()`.
    /// 4. Awaits a 35=W reflecting the post-cancel book (zero bid / zero ask).
    /// 5. Asserts `RptSeq = lastSeenSeq + 1` (no double-emit from PRE_OPEN).
    @Test
    @DisplayName("end of day cancellation broadcasts empty snapshot to incremental subscriber")
    void endOfDayCancellationBroadcastsEmptySnapshotToIncrementalSubscriber()
            throws Exception {
        artioMarketDataClient.subscribeIncremental("AAPL");
        artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT); // initial baseline

        // Submit a DAY limit order (default TIF is DAY).
        String id = UUID.randomUUID().toString().substring(0, 8);
        artioOrderEntryClient.send(limitOrder(id, "AAPL", '1', "17", "91"));
        artioOrderEntryClient.awaitExecReport(id, TIMEOUT);
        FixView preEodDelta = artioMarketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int lastSeenSeq = preEodDelta.getInt(FixTags.RPT_SEQ);

        // Trigger EOD reset. CANCEL_ALL_DAY goes through the matching layer
        // and InstrumentProcessor fans out a BookChanged snapshot of the
        // post-cancel (now empty) book.
        scheduler.runEndOfDayReset();

        // 35=W with zero bid and ask levels arrives at the subscriber.
        FixView eodSnap = artioMarketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(eodSnap.getString(FixTags.MSG_TYPE)).isEqualTo("W");
        assertThatSnapshot(eodSnap)
                .hasSymbol("AAPL")
                .hasEmptyBook();
        assertThat(eodSnap.getInt(FixTags.RPT_SEQ))
                .as("EOD 35=W RptSeq advances by exactly 1 past the last delta")
                .isEqualTo(lastSeenSeq + 1);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static Encoder limitOrder(final String clOrdId, final String symbol,
                                       final char side, final String qty, final String price) {
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol(symbol)
                .side(side)
                .orderType('2')
                .quantity(qty)
                .price(price)
                .build();
    }
}
