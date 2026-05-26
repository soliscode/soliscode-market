package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.IncrementalTopologyASystemTest;
import com.soliscode.market.test.fix.builder.NewOrderSingleBuilder;

import quickfix.Message;
import quickfix.field.MDEntryPx;
import quickfix.field.MDEntrySize;
import quickfix.field.MDEntryType;
import quickfix.field.MDReqID;
import quickfix.field.MDUpdateAction;
import quickfix.field.MsgType;
import quickfix.field.NoMDEntries;
import quickfix.field.RptSeq;
import quickfix.field.Symbol;

import static org.assertj.core.api.Assertions.assertThat;

/// Topology A integration tests for Feature 026 — incremental market data.
///
/// Exercises the end-to-end path from FIX `MarketDataRequest (35=V,
/// MDUpdateType=1)` through `InstrumentProcessor` `BookDelta` emission,
/// `MarketDataFIXAcceptor` 35=X delivery, and `DepthCacheEntry.applyDelta`.
///
/// Covers the integration variants of AC-IMD-01, AC-IMD-02, AC-IMD-07,
/// AC-IMD-11, and the re-subscribe / replace-existing portion of AC-IMD-15.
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
    void incrementalSubscribe_receivesInitialSnapshot_thenIncrementalRefresh()
            throws Exception {
        marketDataClient.subscribeIncremental("AAPL");

        // Initial 35=W (Rule IMD-04).
        Message snap = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(snap.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        assertThat(snap.getString(Symbol.FIELD)).isEqualTo("AAPL");
        long baselineSeq = snap.isSetField(RptSeq.FIELD)
                ? snap.getInt(RptSeq.FIELD) : 0L;

        // Submit a limit order — book change generates a BookDelta.
        String orderId = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(orderId).symbol("AAPL").side('1').orderType('2')
                .quantity("75").price("96").build());
        orderEntryClient.awaitExecReport(orderId, TIMEOUT);

        // AC-IMD-02: 35=X with RptSeq > baselineSeq.
        Message inc = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getHeader().getString(MsgType.FIELD)).isEqualTo("X");
        assertThat(inc.getInt(RptSeq.FIELD)).isGreaterThan((int) baselineSeq);

        // Inspect the entry: ADD on the bid side at 96.0 / 75.
        assertThat(inc.getInt(NoMDEntries.FIELD)).isGreaterThanOrEqualTo(1);
        quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries entry =
                new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        inc.getGroup(1, entry);
        assertThat(entry.getChar(MDUpdateAction.FIELD)).isEqualTo('0'); // New
        assertThat(entry.getChar(MDEntryType.FIELD)).isEqualTo(MDEntryType.BID);
        assertThat(entry.getDouble(MDEntryPx.FIELD)).isEqualTo(96.0);
        assertThat(entry.getDouble(MDEntrySize.FIELD)).isEqualTo(75.0);
    }

    /// AC-IMD-11 (integration) + AC-IMD-15 idempotency: `DepthCache` is kept
    /// current by every delta, so re-subscribing receives a snapshot
    /// reflecting the latest book state.
    @Test
    void resubscribe_receivesFreshSnapshotReflectingCurrentBook()
            throws Exception {
        marketDataClient.subscribeIncremental("MSFT");
        marketDataClient.awaitSnapshot("MSFT", TIMEOUT);  // initial baseline

        // Build a small book via two orders — each produces a delta.
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("MSFT").side('1').orderType('2')
                .quantity("40").price("100").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);
        marketDataClient.awaitIncremental("MSFT", TIMEOUT);

        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("MSFT").side('1').orderType('2')
                .quantity("60").price("99").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);
        marketDataClient.awaitIncremental("MSFT", TIMEOUT);

        // Re-subscribe (Rule IMD-15). Acceptor replaces the existing
        // subscription and delivers a fresh initial 35=W stamped with the
        // latest sequence.
        marketDataClient.clearCaptured();
        marketDataClient.subscribeIncremental("MSFT");

        Message fresh = marketDataClient.awaitSnapshot("MSFT", TIMEOUT);
        assertThat(fresh.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        assertThat(fresh.getString(Symbol.FIELD)).isEqualTo("MSFT");
        // Two bid levels (100, 99) — DepthCache reflects both deltas.
        int totalEntries = fresh.getInt(NoMDEntries.FIELD);
        assertThat(totalEntries).isGreaterThanOrEqualTo(2);
        // Verify both prices appear by walking the groups.
        boolean saw100 = false;
        boolean saw99 = false;
        for (int i = 1; i <= totalEntries; i++) {
            quickfix.fix44.MarketDataSnapshotFullRefresh.NoMDEntries grp =
                    new quickfix.fix44.MarketDataSnapshotFullRefresh.NoMDEntries();
            fresh.getGroup(i, grp);
            if (grp.getChar(MDEntryType.FIELD) == MDEntryType.BID) {
                double px = grp.getDouble(MDEntryPx.FIELD);
                if (px == 100.0) {
                    saw100 = true;
                    assertThat(grp.getDouble(MDEntrySize.FIELD)).isEqualTo(40.0);
                } else if (px == 99.0) {
                    saw99 = true;
                    assertThat(grp.getDouble(MDEntrySize.FIELD)).isEqualTo(60.0);
                }
            }
        }
        assertThat(saw100).as("DepthCache should reflect bid at 100.0").isTrue();
        assertThat(saw99).as("DepthCache should reflect bid at 99.0").isTrue();
    }

    /// AC-IMD-07 (integration variant): the second incremental subscribe
    /// for the same `(session, symbol)` pair replaces the first and the
    /// new `MDReqID` flows through to subsequent 35=X messages.
    @Test
    void resubscribe_subsequentDeltaCarriesNewMDReqId() throws Exception {
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", TIMEOUT);

        // Trigger one delta on the original subscription.
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("10").price("95").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);
        Message firstX = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        String firstReqId = firstX.getString(MDReqID.FIELD);

        // Re-subscribe (Rule IMD-15) — new MDReqID; old subscription
        // replaced. Capture the fresh initial snapshot's MDReqID.
        marketDataClient.clearCaptured();
        marketDataClient.subscribeIncremental("AAPL");
        Message fresh = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        String secondReqId = fresh.getString(MDReqID.FIELD);
        assertThat(secondReqId).isNotEqualTo(firstReqId);

        // Subsequent delta echoes the NEW MDReqID, confirming the old
        // subscription is no longer active.
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("20").price("94").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);
        Message inc = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getString(MDReqID.FIELD)).isEqualTo(secondReqId);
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
    void gapDetected_resubscribeDeliversFreshSnapshot_thenContiguousDeltaStream()
            throws Exception {
        marketDataClient.subscribeIncremental("AAPL");
        Message baseline = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(baseline.getHeader().getString(MsgType.FIELD)).isEqualTo("W");

        // Pre-gap delta — this is the last 35=X the subscriber saw before
        // the (simulated) gap. Capture its seq.
        String id1 = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id1).symbol("AAPL").side('1').orderType('2')
                .quantity("30").price("98").build());
        orderEntryClient.awaitExecReport(id1, TIMEOUT);
        Message preGapDelta = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int lastSeenSeq = preGapDelta.getInt(RptSeq.FIELD);

        // Simulated gap: a second book change advances the server's
        // per-instrument sequence, but the subscriber notionally "missed"
        // this 35=X. From the subscriber's perspective, when it next polls
        // it sees an RptSeq that is not `lastSeenSeq + 1`, detects the gap,
        // and re-subscribes. We model the miss by consuming (but ignoring)
        // the 35=X here.
        String id2 = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id2).symbol("AAPL").side('1').orderType('2')
                .quantity("40").price("97").build());
        orderEntryClient.awaitExecReport(id2, TIMEOUT);
        Message missedDelta = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int missedSeq = missedDelta.getInt(RptSeq.FIELD);
        assertThat(missedSeq).isEqualTo(lastSeenSeq + 1);

        // Gap recovery: re-subscribe with MDUpdateType=1 (Rule IMD-06).
        // Clear captured state first so we can assert the exact set of
        // messages delivered after the re-subscribe.
        marketDataClient.clearCaptured();
        marketDataClient.subscribeIncremental("AAPL");

        // Fresh 35=W baseline reflects current book state with an RptSeq
        // at least as high as the last applied delta. No server-side
        // replay — the subscriber's "missed" 35=X is not re-delivered.
        Message recovered = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(recovered.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        assertThat(recovered.getString(Symbol.FIELD)).isEqualTo("AAPL");
        int snapshotSeq = recovered.getInt(RptSeq.FIELD);
        assertThat(snapshotSeq).isGreaterThanOrEqualTo(missedSeq);

        // Re-subscribe does not trigger replay; no 35=X should have been
        // delivered in the same pass as the fresh 35=W.
        marketDataClient.assertNoIncrementalWithin("AAPL",
                java.time.Duration.ofMillis(200));

        // Subsequent book-changing operation produces a 35=X with RptSeq
        // contiguous with the recovered snapshot's seq — the incremental
        // stream has resumed cleanly.
        String id3 = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id3).symbol("AAPL").side('1').orderType('2')
                .quantity("50").price("96").build());
        orderEntryClient.awaitExecReport(id3, TIMEOUT);
        Message resumed = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(resumed.getHeader().getString(MsgType.FIELD)).isEqualTo("X");
        assertThat(resumed.getInt(RptSeq.FIELD)).isEqualTo(snapshotSeq + 1);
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
    void preOpenLimitOrder_producesIncrementalRefreshWithAddAction()
            throws Exception {
        // Transition AAPL into PRE_OPEN. `TradingScheduler.triggerPreOpen`
        // is the same direct-invocation hook AuctionLifecycleSystemTest uses
        // (decision Q4c — no wall-clock timing).
        scheduler.triggerPreOpen(AAPL_ID);

        marketDataClient.subscribeIncremental("AAPL");
        Message baseline = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(baseline.getHeader().getString(MsgType.FIELD)).isEqualTo("W");

        // Limit order during PRE_OPEN: ExecReport acks it as accepted (150=0).
        String id = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("42").price("97").build());
        orderEntryClient.awaitExecReport(id, TIMEOUT);

        // 35=X arrives with exactly one entry: ADD / bid / 97.0 / 42.
        Message inc = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        assertThat(inc.getHeader().getString(MsgType.FIELD)).isEqualTo("X");
        assertThat(inc.getInt(NoMDEntries.FIELD)).isEqualTo(1);

        quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries entry =
                new quickfix.fix44.MarketDataIncrementalRefresh.NoMDEntries();
        inc.getGroup(1, entry);
        assertThat(entry.getChar(MDUpdateAction.FIELD))
                .as("PRE_OPEN limit order produces an ADD delta entry")
                .isEqualTo('0');
        assertThat(entry.getChar(MDEntryType.FIELD)).isEqualTo(MDEntryType.BID);
        assertThat(entry.getDouble(MDEntryPx.FIELD)).isEqualTo(97.0);
        assertThat(entry.getDouble(MDEntrySize.FIELD)).isEqualTo(42.0);
    }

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
    void haltedTransition_broadcastsSingleSnapshot_toIncrementalSubscriber()
            throws Exception {
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", TIMEOUT); // initial baseline

        // Establish a non-empty book with one order under CONTINUOUS.
        String id = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("55").price("93").build());
        orderEntryClient.awaitExecReport(id, TIMEOUT);
        Message preHaltDelta = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int lastSeenSeq = preHaltDelta.getInt(RptSeq.FIELD);

        // Trigger the HALTED transition via the scheduler hook. Rule IMD-10
        // mandates a `35=W` snapshot broadcast to every subscriber on entry.
        scheduler.transition(AAPL_ID, TradingState.HALTED, AuctionSubPhase.NONE);

        Message haltSnap = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(haltSnap.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        assertThat(haltSnap.getString(Symbol.FIELD)).isEqualTo("AAPL");
        assertThat(haltSnap.getInt(RptSeq.FIELD))
                .as("HALTED 35=W advances RptSeq by exactly 1")
                .isEqualTo(lastSeenSeq + 1);

        // The snapshot reflects the frozen book (one bid at 93 / 55).
        int totalEntries = haltSnap.getInt(NoMDEntries.FIELD);
        assertThat(totalEntries).isGreaterThanOrEqualTo(1);
        boolean sawRestingBid = false;
        for (int i = 1; i <= totalEntries; i++) {
            quickfix.fix44.MarketDataSnapshotFullRefresh.NoMDEntries grp =
                    new quickfix.fix44.MarketDataSnapshotFullRefresh.NoMDEntries();
            haltSnap.getGroup(i, grp);
            if (grp.getChar(MDEntryType.FIELD) == MDEntryType.BID
                    && grp.getDouble(MDEntryPx.FIELD) == 93.0
                    && grp.getDouble(MDEntrySize.FIELD) == 55.0) {
                sawRestingBid = true;
            }
        }
        assertThat(sawRestingBid)
                .as("HALTED 35=W carries the current (frozen) book state")
                .isTrue();

        // No further deltas while halted. Short window is sufficient — the
        // acceptor polls every 10 ms.
        marketDataClient.assertNoIncrementalWithin("AAPL",
                java.time.Duration.ofMillis(200));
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
    void endOfDayCancellation_broadcastsEmptySnapshot_toIncrementalSubscriber()
            throws Exception {
        marketDataClient.subscribeIncremental("AAPL");
        marketDataClient.awaitSnapshot("AAPL", TIMEOUT); // initial baseline

        // Submit a DAY limit order (default TIF is DAY).
        String id = UUID.randomUUID().toString().substring(0, 8);
        orderEntryClient.send(NewOrderSingleBuilder.create()
                .clOrdId(id).symbol("AAPL").side('1').orderType('2')
                .quantity("17").price("91").build());
        orderEntryClient.awaitExecReport(id, TIMEOUT);
        Message preEodDelta = marketDataClient.awaitIncremental("AAPL", TIMEOUT);
        int lastSeenSeq = preEodDelta.getInt(RptSeq.FIELD);

        // Trigger EOD reset. CANCEL_ALL_DAY goes through the matching layer
        // and InstrumentProcessor fans out a BookChanged snapshot of the
        // post-cancel (now empty) book.
        scheduler.runEndOfDayReset();

        // 35=W with zero bid and ask levels arrives at the subscriber.
        Message eodSnap = marketDataClient.awaitSnapshot("AAPL", TIMEOUT);
        assertThat(eodSnap.getHeader().getString(MsgType.FIELD)).isEqualTo("W");
        assertThat(eodSnap.getString(Symbol.FIELD)).isEqualTo("AAPL");
        assertThat(eodSnap.getInt(NoMDEntries.FIELD))
                .as("EOD snapshot has zero bid and ask levels")
                .isZero();
        assertThat(eodSnap.getInt(RptSeq.FIELD))
                .as("EOD 35=W RptSeq advances by exactly 1 past the last delta")
                .isEqualTo(lastSeenSeq + 1);
    }
}
