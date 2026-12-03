/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.fixoe.spi.OeCodes;

/// T-0150 — turns a failed matching dispatch (shard queue full) into a
/// deterministic, client-visible outcome instead of a silent drop.
///
/// Before this handler existed, `SessionDispatcher.dispatch()` returning
/// `false` was logged at WARN and forgotten: for a NewOrderSingle the
/// order context had already been stored, so the venue kept a phantom
/// "live" order (counted by CoD, mass-cancel and `countNonTerminal`)
/// that matching had never seen, and the participant received no reject.
///
/// Per command type:
///
///   - **NEW_ORDER** — the just-stored context is removed (no phantom)
///     and the participant receives `ExecutionReport ExecType=8` with a
///     venue-busy reason. The rate-limit token consumed on ingress is
///     deliberately NOT refunded: the venue is saturated, and refunding
///     would let the client re-send at full rate — token consumption IS
///     the correct backpressure. The OTR order record similarly stands.
///   - **CANCEL / CANCEL_REPLACE** — the live order is untouched at
///     matching, so session state is restored to the pre-request shape:
///     the ClOrdID chain rolls back to the pre-mutation value and (for
///     replace) `pendingReplace` clears; the participant receives
///     `OrderCancelReject (35=9)`.
///   - **Other types** (derived cancels, broadcasts) have no requesting
///     client; the caller handles bookkeeping — this handler only logs.
public final class MatchingDispatchFailureHandler {

    /// Reason text sent to the participant on a venue-busy reject.
    public static final String VENUE_BUSY_TEXT = "Venue busy - request not processed (queue full)";

    private static final Logger LOG = LoggerFactory.getLogger(MatchingDispatchFailureHandler.class);

    private final OrderContextStore orderContextStore;
    private final @Nullable ExposureReleaseHandler exposureReleaseHandler;

    /// Creates the handler.
    ///
    /// @param orderContextStoreArg session order-context store (rollback target)
    public MatchingDispatchFailureHandler(final OrderContextStore orderContextStoreArg) {
        this(orderContextStoreArg, null);
    }

    /// Creates the handler with the exposure tracker hook, so a cancel/replace that cannot be
    /// queued also gives back the exposure its pre-trade check added (T-0219).
    ///
    /// @param orderContextStoreArg the order context store
    /// @param exposureReleaseHandlerArg releases tracked exposure, or `null` if none is tracked
    public MatchingDispatchFailureHandler(final OrderContextStore orderContextStoreArg,
            final @Nullable ExposureReleaseHandler exposureReleaseHandlerArg) {
        this.orderContextStore = orderContextStoreArg;
        this.exposureReleaseHandler = exposureReleaseHandlerArg;
    }

    /// T-0520: the log entry of an order that entered suspended could not be sent. The order is
    /// dropped and refused, as a new order whose command could not be sent is.
    ///
    /// @param orderId the order
    /// @param rejectCallback reject sink for the originating session
    public void onSuspendedDispatchFailure(final long orderId, final RejectSink rejectCallback) {
        LOG.error("Dispatch of a suspended order's entry FAILED: orderId={}", orderId);
        orderContextStore.remove(orderId);
        if (exposureReleaseHandler != null) {
            exposureReleaseHandler.releaseOrder(orderId);
        }
        rejectCallback.rejectOrderWithReason(orderId, 0, VENUE_BUSY_TEXT);
    }

    /// Rolls back session-side state for the failed command and sends the
    /// appropriate client-visible reject through `rejectCallback`.
    ///
    /// @param cmd the command whose dispatch failed
    /// @param rejectCallback reject sink for the originating session; null
    ///                       for derived commands with no requesting client
    public void onDispatchFailure(final MatchingCommand cmd,
            final @Nullable RejectSink rejectCallback) {
        final int ct = cmd.commandType();
        final long orderId = cmd.orderId();
        LOG.error("Matching dispatch FAILED (shard queue full): commandType={} orderId={} sessionId={}",
                ct, orderId, cmd.sessionId());

        if (ct == CommandType.NEW_ORDER.wireValue()) {
            orderContextStore.remove(orderId);
            // T-0221: the order never reached matching, so no terminal event will release the
            // exposure its pre-trade check counted.
            if (exposureReleaseHandler != null) {
                exposureReleaseHandler.releaseOrder(orderId);
            }
            if (rejectCallback != null) {
                rejectCallback.rejectOrderWithReason(orderId, 0, VENUE_BUSY_TEXT);
            }
        } else if (ct == CommandType.CANCEL.wireValue() || ct == CommandType.CANCEL_REPLACE.wireValue()) {
            // The request was never forwarded: undo everything accepting it changed (T-0219).
            MutableOrderContext ctx = orderContextStore.get(orderId);
            if (ctx != null) {
                MutableOrderContext.PendingRequest request = ctx.pendingRequest();
                if (request != null) {
                    if (exposureReleaseHandler != null) {
                        exposureReleaseHandler.undoRequest(ctx, request);
                    }
                    // T-0378: the end is recorded before the reject, unlike the poller's refusal: matching
                    // never had the command, so no event would answer it after a restart, and a request
                    // left pending would refuse every later one.
                    orderContextStore.restoreAfterRefusal(orderId, request);
                } else {
                    // A derived cancel (mass cancel, cancel-on-disconnect) changed nothing.
                    ctx.setPendingReplace(false);
                    ctx.setCancelRequested(false);
                }
            }
            if (rejectCallback != null) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, ctx, VENUE_BUSY_TEXT);
            }
        }
        // Broadcast / derived command types: bookkeeping is the caller's
        // responsibility (e.g. CoD skips its pending registration; mass
        // cancel counts the failure) — the ERROR log above is the floor.
    }

    // After a failed cancel/replace dispatch the order remains live at
    // matching under its PRE-request ClOrdID, so the session index must
    // reference that value again. The translator's pre-dispatch
    // `updateClOrdId` recorded the prior value as `prevClOrdId`; rolling
    // forward to it restores the FIX-visible chain (per spec, after an
    // OrderCancelReject the order continues under the pre-request
    // ClOrdID).
}
