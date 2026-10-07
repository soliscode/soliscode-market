package com.soliscode.market.session;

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

    private final OpenOrderTracker openOrderTracker;
    private final FirmOpenOrderTracker firmOpenOrderTracker;
    private final OrderContextStore orderContextStore;

    /// Creates a handler wired to the given trackers and context store.
    ///
    /// @param openOrderTrackerArg per-account open order exposure tracker
    /// @param firmOpenOrderTrackerArg per-firm open order exposure tracker
    /// @param orderContextStoreArg store for looking up order context on terminal events
    public ExposureReleaseHandler(
            final OpenOrderTracker openOrderTrackerArg,
            final FirmOpenOrderTracker firmOpenOrderTrackerArg,
            final OrderContextStore orderContextStoreArg) {
        this.openOrderTracker = openOrderTrackerArg;
        this.firmOpenOrderTracker = firmOpenOrderTrackerArg;
        this.orderContextStore = orderContextStoreArg;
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
        long orderId = event.orderId();
        openOrderTracker.removeOrder(orderId);

        MutableOrderContext ctx = orderContextStore.get(orderId);
        if (ctx != null && ctx.firmId() > 0) {
            /// The notional to release is the original order notional that was
            /// recorded at entry time. We approximate it from the context's
            /// price * quantity. The tracker itself stores the exact value that
            /// was passed to tryAddOrder; for the firm tracker we pass the same
            /// approximation and the tracker handles the case where the orderId
            /// was never tracked (no-op).
            long notional = ctx.price() * ctx.quantity();
            firmOpenOrderTracker.removeOrder(ctx.firmId(), notional);
        }
    }

    /// T-0219 — Removes the exposure a refused cancel/replace request added when its
    /// pre-trade check ran, so the order's exposure is what it was before the request.
    /// @param ctx the order's context
    /// @param request the refused request
    public void undoRequest(final MutableOrderContext ctx, final MutableOrderContext.PendingRequest request) {
        openOrderTracker.undoReAdd(ctx.orderId(), request.priorSessionNotional(), request.addedSessionNotional());
        if (ctx.firmId() > 0 && request.addedFirmNotional() > 0) {
            firmOpenOrderTracker.removeOrder(ctx.firmId(), request.addedFirmNotional());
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
