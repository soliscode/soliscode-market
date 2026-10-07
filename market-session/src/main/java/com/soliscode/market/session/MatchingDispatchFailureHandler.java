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

    /// Creates the handler.
    ///
    /// @param orderContextStoreArg session order-context store (rollback target)
    public MatchingDispatchFailureHandler(final OrderContextStore orderContextStoreArg) {
        this.orderContextStore = orderContextStoreArg;
    }

    /// Rolls back session-side state for the failed command and sends the
    /// appropriate client-visible reject through `rejectCallback`.
    ///
    /// @param cmd the command whose dispatch failed
    /// @param rejectCallback reject sink for the originating session; null
    ///                       for derived commands with no requesting client
    public void onDispatchFailure(final MatchingCommand cmd,
            final ArtioFixTranslator.@Nullable RejectionCallback rejectCallback) {
        final int ct = cmd.commandType();
        final long orderId = cmd.orderId();
        LOG.error("Matching dispatch FAILED (shard queue full): commandType={} orderId={} sessionId={}",
                ct, orderId, cmd.sessionId());

        if (ct == CommandType.NEW_ORDER.wireValue()) {
            orderContextStore.remove(orderId);
            if (rejectCallback != null) {
                rejectCallback.rejectOrderWithReason(orderId, 0, VENUE_BUSY_TEXT);
            }
        } else if (ct == CommandType.CANCEL.wireValue()) {
            MutableOrderContext ctx = orderContextStore.get(orderId);
            if (ctx != null) {
                // T-0214: the cancel request was not forwarded, so no confirmation answers it.
                ctx.setCancelRequested(false);
            }
            restoreClOrdIdChain(orderId);
            if (rejectCallback != null) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, ctx, VENUE_BUSY_TEXT);
            }
        } else if (ct == CommandType.CANCEL_REPLACE.wireValue()) {
            MutableOrderContext ctx = orderContextStore.get(orderId);
            if (ctx != null) {
                ctx.setPendingReplace(false);
            }
            restoreClOrdIdChain(orderId);
            if (rejectCallback != null) {
                rejectCallback.rejectCancel(OeCodes.CXL_REJ_OTHER, ctx, VENUE_BUSY_TEXT);
            }
        }
        // Broadcast / derived command types: bookkeeping is the caller's
        // responsibility (e.g. CoD skips its pending registration; mass
        // cancel counts the failure) — the ERROR log above is the floor.
    }

    /// After a failed cancel/replace dispatch the order remains live at
    /// matching under its PRE-request ClOrdID, so the session index must
    /// reference that value again. The translator's pre-dispatch
    /// `updateClOrdId` recorded the prior value as `prevClOrdId`; rolling
    /// forward to it restores the FIX-visible chain (per spec, after an
    /// OrderCancelReject the order continues under the pre-request
    /// ClOrdID).
    private void restoreClOrdIdChain(final long orderId) {
        MutableOrderContext ctx = orderContextStore.get(orderId);
        if (ctx != null && ctx.prevClOrdId() != null) {
            orderContextStore.updateClOrdId(orderId, ctx.prevClOrdId());
        }
    }
}
