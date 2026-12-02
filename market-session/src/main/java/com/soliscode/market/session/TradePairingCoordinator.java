/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.api.VenueClockAware;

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
public final class TradePairingCoordinator implements VenueClockAware {

    private final OrderContextStore orderContextStore;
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
    private @Nullable String pendingAggressorClOrdId;
    private @Nullable MutableOrderContext pendingAggressorCtx;

    /// T-0218: the venue clock; see [#setVenueClock].
    private volatile VenueClock venueClock = VenueClock.SYSTEM;

    /// Creates a coordinator wired to the given stores and
    /// dispatcher.
    ///
    /// @param orderContextStoreArg order context store for lookups
    /// @param dropCopyDispatcherArg fans out reports to drop-copy
    ///        sessions
    public TradePairingCoordinator(
            final OrderContextStore orderContextStoreArg,
            final @Nullable DropCopyDispatcher dropCopyDispatcherArg) {
        this.orderContextStore = orderContextStoreArg;
        this.dropCopyDispatcher = dropCopyDispatcherArg;
    }

    /// T-0218: sets the venue clock this component reads the time of day from (the system clock
    /// until set). Called once by the wiring, before the component is used.
    ///
    /// @param venueClockArg the venue clock
    @Override
    public void setVenueClock(final VenueClock venueClockArg) {
        this.venueClock = venueClockArg;
    }

    /// Returns `true` when both the builder and dispatcher are
    /// present. When this returns `false` the coordinator is a
    /// no-op and callers may skip the `.onEvent` call entirely.
    ///
    /// @return `true` if drop copy is enabled
    public boolean isEnabled() {
        return dropCopyDispatcher != null;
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
        if (dropCopyDispatcher == null) {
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
            // T-0387: as the fill's ExecutionReport reports it, taken while the fill is current.
            pendingAggressorClOrdId   = ctx.reportedClOrdId(event);
            return;
        }

        // Second leg: snapshot both sides into an immutable record and
        // hand off to the dispatcher. The consumer thread builds the
        // Artio TradeCaptureReportEncoder on its own thread (T-0129
        // slice 4c2g — Artio encoders carry their own buffer and
        // must not be shared across threads).
        MutableOrderContext aggressorCtx = Objects.requireNonNull(
                pendingAggressorCtx, "pendingAggressorCtx must be set when pendingValid=true");

        DropCopyTradeRecord.DropCopySideSnapshot aggressorSide =
                new DropCopyTradeRecord.DropCopySideSnapshot(
                        aggressorCtx.side(),
                        pendingAggressorOrderId,
                        Objects.requireNonNull(pendingAggressorClOrdId),
                        pendingAggressorCumQty,
                        pendingAggressorLeavesQty,
                        aggressorCtx.account(),
                        aggressorCtx.execInst(),
                        pendingAggressorLeavesQty == 0 ? '2' : '1');

        DropCopyTradeRecord.DropCopySideSnapshot passiveSide =
                new DropCopyTradeRecord.DropCopySideSnapshot(
                        ctx.side(),
                        event.orderId(),
                        ctx.reportedClOrdId(event),
                        event.cumulativeQuantity(),
                        event.leavesQuantity(),
                        ctx.account(),
                        ctx.execInst(),
                        event.leavesQuantity() == 0 ? '2' : '1');

        DropCopyTradeRecord record = new DropCopyTradeRecord(
                /* transType = New */ 0,
                pendingAggressorFillPrice,
                pendingAggressorFillQty,
                venueClock.millis(),
                aggressorCtx.firmId(),
                ctx.firmId(),
                aggressorCtx.symbol(),
                aggressorSide,
                passiveSide,
                DropCopyTradeRecord.ORDER_BOOK,
                // T-0307: the fill id both sides share (0 for an auction fill: 880 left off).
                event.fillId(),
                0L,
                false,
                // T-0511: with the fill's log incarnation, the same trade id as on its ExecutionReports.
                event.logIncarnation());

        dropCopyDispatcher.fanOut(record);

        // Clear pending state.
        pendingValid              = false;
        pendingAggressorCtx       = null;
        pendingAggressorClOrdId   = null;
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
        pendingAggressorClOrdId   = null;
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

}
