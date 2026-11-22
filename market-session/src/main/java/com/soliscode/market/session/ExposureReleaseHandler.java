/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;

/// Releases open-order exposure from `OpenOrderTracker` and
/// `FirmOpenOrderTracker` when an order reaches a terminal state
/// (Fill, Cancel, Reject, Expired).
///
/// Invoked from `SessionResponsePoller.routeToSession` on the
/// single response-poller thread, after the event has been routed to the
/// owning `SessionHandler`. This placement matches the
/// `TradePairingCoordinator` pattern introduced by Phase A.2 and
/// avoids adding any new cross-layer dependencies — the session thread
/// records exposure at order-entry time (via `PreTradeValidator`
/// step 24), and the poller thread releases it at terminal-event time.
///
/// The tracker's `removeOrder` / `removeOrder(firmId, notional)`
/// are idempotent: calling them for an orderId that was never tracked (e.g.
/// a rejected order whose exposure was never added because validation
/// failed at an earlier step) is a harmless no-op. This guarantees that
/// every event can be forwarded to this handler without a pre-check.
///
/// **Thread safety.** NOT thread-safe. Called exclusively from the
/// poller thread.
public final class ExposureReleaseHandler {

    private final OpenOrderTrackers openOrderTracker;
    private final @Nullable RestingOrderCounts restingOrderCounts;
    private final FirmOpenOrderTracker firmOpenOrderTracker;

    /// Creates a handler wired to the given trackers. Each tracker knows what it holds for an
    /// order, so no order context is needed to release it (T-0221).
    ///
    /// @param openOrderTrackerArg the per-session exposure trackers
    /// @param firmOpenOrderTrackerArg per-firm open order exposure tracker
    public ExposureReleaseHandler(
            final OpenOrderTrackers openOrderTrackerArg,
            final FirmOpenOrderTracker firmOpenOrderTrackerArg) {
        this(openOrderTrackerArg, firmOpenOrderTrackerArg, null);
    }

    /// Creates a handler that also releases orders from the resting-order counts (T-0260).
    ///
    /// @param openOrderTrackerArg the per-session exposure trackers
    /// @param firmOpenOrderTrackerArg the per-firm exposure tracker
    /// @param restingOrderCountsArg the resting-order counts, or `null` for none
    public ExposureReleaseHandler(
            final OpenOrderTrackers openOrderTrackerArg,
            final FirmOpenOrderTracker firmOpenOrderTrackerArg,
            final @Nullable RestingOrderCounts restingOrderCountsArg) {
        this.openOrderTracker = openOrderTrackerArg;
        this.firmOpenOrderTracker = firmOpenOrderTrackerArg;
        this.restingOrderCounts = restingOrderCountsArg;
    }

    /// Called for every `MatchingEvent` drained from the matching
    /// outbound transport. Only terminal events trigger an exposure release;
    /// non-terminal events are no-ops.
    ///
    /// Terminal event detection: an event is terminal when
    /// `leavesQuantity == 0` (full fill or cancel) or
    /// `execType` is `3` (Cancelled), `4` (Rejected),
    /// or `6` (Expired). Partial fills (`execType == 1`,
    /// `leavesQuantity > 0`) are NOT terminal — the order still
    /// rests and its exposure is unchanged.
    /// @param event the matching event to process
    public void onEvent(final MatchingEvent event) {
        // T-0219: a refused cancel or cancel/replace ends nothing; the order keeps its exposure.
        if (event.isRequestRefusal() || !isTerminal(event)) {
            return;
        }
        releaseOrder(event.orderId());
    }

    /// Releases everything tracked for an order, for the session and for the firm: exactly
    /// what the trackers hold for it, so the totals return to what they were before the order,
    /// however often it was replaced (T-0221). Also used for a new order that could not be
    /// forwarded to matching and so will never produce a terminal event.
    ///
    /// @param orderId the order
    public void releaseOrder(final long orderId) {
        openOrderTracker.removeOrder(orderId);
        firmOpenOrderTracker.removeOrder(orderId);
        final RestingOrderCounts counts = restingOrderCounts;
        if (counts != null) {
            counts.remove(orderId);
        }
    }

    /// T-0219 / T-0221 — Puts the order's exposure back to what the trackers held for it before
    /// a cancel/replace request that was refused or could not be forwarded.
    /// @param ctx the order's context
    /// @param request the refused request
    public void undoRequest(final MutableOrderContext ctx, final MutableOrderContext.PendingRequest request) {
        if (request.sessionExposureChanged()) {
            openOrderTracker.restoreOrder(ctx.orderId(), request.priorSessionNotional());
        }
        if (request.firmExposureChanged()) {
            firmOpenOrderTracker.restoreOrder(ctx.firmId(), ctx.orderId(), request.priorFirmNotional());
        }
    }

        private static boolean isTerminal(final MatchingEvent event) {
        int execType = event.execType();
        // Cancelled(3), Rejected(4), Expired(6)
        if (execType == 3 || execType == 4 || execType == 6) {
            return true;
        }
        // Full fill: execType == 2 (Fill) with leavesQuantity == 0
        return execType == 2 && event.leavesQuantity() == 0;
    }
}
