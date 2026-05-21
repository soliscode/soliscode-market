package com.soliscode.market.session;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;

import quickfix.Message;

/// Pairs aggressor and passive fill events into `TradeCaptureReport`
/// messages for drop-copy fan-out.
///
/// **Why this exists.** The matching engine emits two events per fill: one
/// for the aggressor's order and one for the resting (passive) order. Both events
/// are written to a single shared outbound transport in immediate succession.
/// Building a `TradeCaptureReport` requires both legs of the pair plus
/// their respective `MutableOrderContext`s.
///
/// Earlier the pairing was performed inline in
/// `SessionHandler.processExecReport(MatchingEvent)` using two
/// per-`SessionHandler` instance fields. That worked only when both legs
/// arrived at the same `SessionHandler` — i.e. when both orders belonged
/// to the same FIX session (a self-trade). For the much more common
/// cross-session fill (CLIENT1 buys, CLIENT2 sells), each handler saw only one
/// leg of the pair and the first leg was stranded indefinitely; **no
/// `TradeCaptureReport` was ever produced for cross-session fills**,
/// so drop copy was silently dead in production for normal trading.
///
/// This coordinator lifts the pairing one layer up — into
/// `SessionResponsePoller.routeToSession`, which is single-threaded and
/// sees every event regardless of which session it routes to. Both legs of any
/// fill are observed by the poller in the order the matching engine emitted
/// them, so a single shared piece of pending-pair state is sufficient.
///
/// **Flyweight safety.** The matching engine reuses `MatchingEvent`
/// instances across commands (`ClobMatchingEngine.MutableMatchingEventImpl`
/// is reset between calls via the result list). The aggressor leg of a pair
/// may be a flyweight whose underlying buffer is overwritten before the
/// passive leg arrives. To stay safe under that race, the coordinator
/// **snapshots** the three fields of the aggressor event that
/// `TradeCaptureReportBuilder.build` actually reads
/// (`fillPrice`, `fillQuantity`, `leavesQuantity`) into
/// private primitive fields, plus a strong reference to the aggressor's
/// `MutableOrderContext` (which is owned by `OrderContextStore`
/// and is not a flyweight).
///
/// **Thread safety.** NOT thread-safe. All entry points must be called
/// from the single thread that drains the matching-side outbound transport
/// (`SessionResponsePoller`'s polling thread).
///
/// **Configuration.** When drop copy is disabled
/// (`market.drop-copy.enabled=false`), the `TradeCaptureReportBuilder`
/// and `DropCopyDispatcher` beans are not created. In that case
/// `SessionConfiguration` should not construct a coordinator at all
/// — see the `.isEnabled()` convenience accessor used by the poller
/// for a defensive null guard.
public final class TradePairingCoordinator {

    private final OrderContextStore orderContextStore;
    private final @Nullable TradeCaptureReportBuilder tradeCaptureReportBuilder;
    private final @Nullable DropCopyDispatcher dropCopyDispatcher;

    /// Pending aggressor leg snapshot. Held in primitive fields (and a strong
    /// reference to the order context) so the buffer is stable even if the
    /// source `MatchingEvent` flyweight is overwritten by the matching
    /// engine before the passive leg arrives.
    private boolean pendingValid;
    private long pendingAggressorOrderId;
    private long pendingAggressorFillPrice;
    private long pendingAggressorFillQty;
    private long pendingAggressorLeavesQty;
    private long pendingAggressorCumQty;
    private @Nullable MutableOrderContext pendingAggressorCtx;

    /// Reusable `MatchingEvent` adapter that exposes the snapshotted
    /// aggressor fields to `TradeCaptureReportBuilder.build`. Allocated
    /// once at construction time so `.onEvent` is allocation-free on the
    /// pairing path.
    private final SnapshotMatchingEvent aggressorSnapshot = new SnapshotMatchingEvent();

    /// Creates a coordinator wired to the given stores and
    /// dispatcher.
    ///
    /// @param orderContextStoreArg order context store for lookups
    /// @param tradeCaptureReportBuilderArg builds TradeCaptureReports
    /// @param dropCopyDispatcherArg fans out reports to drop-copy
    ///        sessions
    public TradePairingCoordinator(
            final OrderContextStore orderContextStoreArg,
            final @Nullable TradeCaptureReportBuilder tradeCaptureReportBuilderArg,
            final @Nullable DropCopyDispatcher dropCopyDispatcherArg) {
        this.orderContextStore = orderContextStoreArg;
        this.tradeCaptureReportBuilder = tradeCaptureReportBuilderArg;
        this.dropCopyDispatcher = dropCopyDispatcherArg;
    }

    /// Returns `true` when both the builder and dispatcher are
    /// present. When this returns `false` the coordinator is a
    /// no-op and callers may skip the `.onEvent` call entirely.
    ///
    /// @return `true` if drop copy is enabled
    public boolean isEnabled() {
        return tradeCaptureReportBuilder != null && dropCopyDispatcher != null;
    }

    /// Called by `SessionResponsePoller` for every `MatchingEvent`
    /// drained from the matching outbound transport. Maintains the pending-pair
    /// state and triggers a `TradeCaptureReport` fan-out when both legs
    /// of a fill have been observed.
    ///
    /// Non-fill events (New, Cancelled, Rejected, Replace, Expired)
    /// are ignored. Fill events whose order context is missing or
    /// whose firm id is not positive are ignored -- they cannot be
    /// associated with a drop-copy subscription.
    ///
    /// @param event the matching event to process
    public void onEvent(final MatchingEvent event) {
        if (tradeCaptureReportBuilder == null || dropCopyDispatcher == null) {
            return;
        }
        // ExecType wire values: 1=PartialFill, 2=Fill (see com.soliscode.market.api.ExecType)
        int execType = event.execType();
        boolean isFill = execType == 1 || execType == 2;
        if (!isFill) {
            return;
        }

        MutableOrderContext ctx = orderContextStore.get(event.orderId());
        if (ctx == null || ctx.firmId() <= 0) {
            return;
        }

        if (!pendingValid) {
            // First leg: snapshot aggressor fields and stash the context.
            pendingValid             = true;
            pendingAggressorOrderId  = event.orderId();
            pendingAggressorFillPrice = event.fillPrice();
            pendingAggressorFillQty   = event.fillQuantity();
            pendingAggressorLeavesQty = event.leavesQuantity();
            pendingAggressorCumQty    = event.cumulativeQuantity();
            pendingAggressorCtx       = ctx;
            return;
        }

        /// Second leg: build TCR and fan out.
        /// pendingAggressorCtx is guaranteed non-null when pendingValid==true
        /// (set together in first-leg path above).
        MutableOrderContext aggressorCtx = Objects.requireNonNull(
                pendingAggressorCtx, "pendingAggressorCtx must be set when pendingValid=true");
        aggressorSnapshot.bind(
                pendingAggressorOrderId,
                pendingAggressorFillPrice,
                pendingAggressorFillQty,
                pendingAggressorLeavesQty,
                pendingAggressorCumQty);

        Message tcr = tradeCaptureReportBuilder.build(
                aggressorSnapshot, aggressorCtx,
                event,             ctx,
                System.currentTimeMillis(),
                /* transType = New */ 0);

        dropCopyDispatcher.fanOut(
                aggressorCtx.firmId(),
                ctx.firmId(),
                tcr);

        // Clear pending state.
        pendingValid              = false;
        pendingAggressorCtx       = null;
        pendingAggressorOrderId   = 0L;
        pendingAggressorFillPrice = 0L;
        pendingAggressorFillQty   = 0L;
        pendingAggressorLeavesQty = 0L;
        pendingAggressorCumQty    = 0L;
    }

    /// Drops any pending half-pair. Idempotent. Used by tests and on graceful
    /// matching-engine restart so a stale aggressor leg from a previous run
    /// does not pair with the first leg of the next run.
    public void reset() {
        pendingValid              = false;
        pendingAggressorCtx       = null;
        pendingAggressorOrderId   = 0L;
        pendingAggressorFillPrice = 0L;
        pendingAggressorFillQty   = 0L;
        pendingAggressorLeavesQty = 0L;
        pendingAggressorCumQty    = 0L;
    }

    /// Test accessor: `true` when an aggressor leg is awaiting its passive partner.
    boolean hasPendingPair() {
        return pendingValid;
    }

    // -------------------------------------------------------------------------
    // Aggressor snapshot adapter
    // -------------------------------------------------------------------------

    /// Mutable `MatchingEvent` that re-exposes the snapshotted aggressor
    /// fields needed by `TradeCaptureReportBuilder.build`. Single instance
    /// per coordinator; rebound on each pair completion. Other fields return
    /// zero / empty values because the builder does not read them on the
    /// aggressor side.
    private static final class SnapshotMatchingEvent implements MatchingEvent {
        private long orderId;
        private long fillPrice;
        private long fillQuantity;
        private long leavesQuantity;
        private long cumulativeQuantity;

        void bind(final long orderIdArg, final long fillPriceArg, final long fillQuantityArg,
                  final long leavesQuantityArg, final long cumulativeQuantityArg) {
            this.orderId            = orderIdArg;
            this.fillPrice          = fillPriceArg;
            this.fillQuantity       = fillQuantityArg;
            this.leavesQuantity     = leavesQuantityArg;
            this.cumulativeQuantity = cumulativeQuantityArg;
        }

        @Override public int  eventType()           { return 1; /* ExecReport */ }
        @Override public long orderId()             { return orderId; }
        @Override public int  execType()            { return 2; /* Fill */ }
        @Override public long fillPrice()           { return fillPrice; }
        @Override public long fillQuantity()        { return fillQuantity; }
        @Override public long leavesQuantity()      { return leavesQuantity; }
        @Override public long cumulativeQuantity()  { return cumulativeQuantity; }
        @Override public long eventSeqNo()          { return 0L; }
        @Override public long receiptTimestampNs()  { return 0L; }
        @Override public long executionTimestampNs() { return 0L; }
        @Override public String clOrdId()           { return ""; }
    }
}
