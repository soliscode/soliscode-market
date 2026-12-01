/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

/// Where the order-entry core sends the refusals of one inbound order-entry request (Feature 042
/// design §4.1, tech design decision 8): an order reject (FIX's `ExecutionReport ExecType=8`) or a
/// cancel reject (FIX's `OrderCancelReject`), each echoing the identifiers the request carried. FIX's
/// is the acceptor's `RejectionCallback` ([ArtioFixTranslator.RejectionCallback], which adds the
/// RFQ refusals); another protocol implements its own, writing the same rejects in its encoding.
///
/// Thread safety: called on the thread that runs the order-entry core, the order-entry library
/// poller's.
public interface RejectSink {

    /// Sends a rejection for an order message.
    ///
    /// @param orderId server-assigned order id
    /// @param reason rejection reason text
    void rejectOrder(long orderId, String reason);

    /// Sends a rejection with an explicit `OrdRejReason` code. The default routes through
    /// [#rejectOrder].
    ///
    /// @param orderId server-assigned order id
    /// @param ordRejReason FIX 4.4 OrdRejReason (tag 103)
    /// @param reason rejection reason text
    default void rejectOrderWithReason(final long orderId, final int ordRejReason, final String reason) {
        rejectOrder(orderId, reason);
    }

    /// Sends a rejection for a cancel or cancel/replace message whose cause carries no specific
    /// reason code and whose order is not known (also used by the mass-cancel and RFQ paths).
    ///
    /// @param reason rejection reason text
    void rejectCancel(String reason);

    /// T-0214 — Sends a rejection for an `OrderCancelRequest` or `OrderCancelReplaceRequest`, with
    /// the reason code and, when it was resolved, the order the request targeted (so the reject can
    /// carry its id and status). The request type is known to the sink from the message being
    /// processed.
    ///
    /// The default drops the code and the order and calls [#rejectCancel(String)].
    ///
    /// @param cxlRejReason canonical cancel reject reason ([com.soliscode.market.api.fixoe.spi.OeCodes] `CXL_REJ_*`)
    /// @param order the targeted order's context, or `null` if it was not resolved
    /// @param reason rejection reason text
    default void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
            final String reason) {
        rejectCancel(reason);
    }

    /// Fired when an inbound new order carries `ExecInst='S' (Suspend)` and passes pre-trade
    /// validation.
    ///
    /// @param ctx the freshly-stored, suspended order context
    default void onOrderSuspended(final MutableOrderContext ctx) { }

    /// Fired when a cancel targets a suspended order.
    ///
    /// @param ctx the suspended order context being cancelled
    default void onSuspendedCancel(final MutableOrderContext ctx) { }

    /// T-0301 — Sends a `BusinessMessageReject (35=j)` for the message being handled, with the
    /// given `BusinessRejectReason (380)` and `BusinessRejectRefID (379)`. The default calls
    /// [#rejectOrder].
    ///
    /// @param businessRejectReason the FIX reason (1 Unknown ID, 6 Not Authorized, ...)
    /// @param refId the id in the refused message (its ClOrdID, QuoteReqID, QuoteID or QuoteRespID)
    /// @param reason rejection reason text
    default void rejectBusiness(final int businessRejectReason, final String refId, final String reason) {
        rejectOrder(0, reason);
    }
}
