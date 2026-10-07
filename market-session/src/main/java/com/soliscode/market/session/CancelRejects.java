package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;

/// Builds the content of an `OrderCancelReject (35=9)` (T-0214): which request it answers, the
/// reason, and the targeted order's id and status when the venue resolved it.
///
/// - **Response to**: a cancel request or a cancel/replace request, from the type of the
///   message being rejected.
/// - **Order id and status**: the real id and current status of an order the venue resolved
///   (including one that has since been filled, cancelled or expired); `NONE` and Rejected for
///   an order it could not resolve (as FIX specifies for an unknown order).
/// - **Reason**: the canonical cancel reject reason the translator raised.
///
/// Thread safety: stateless.
final class CancelRejects {

    /// `OrderID` reported when the request's order is unknown.
    static final String UNKNOWN_ORDER_ID = "NONE";

    private CancelRejects() { }

    /// Fills `view` for a rejected cancel or cancel/replace request.
    ///
    /// @param view the view to fill
    /// @param cancelReplaceRequest `true` if the rejected request was a cancel/replace
    /// @param cxlRejReason canonical cancel reject reason
    /// @param order the targeted order's context, or `null` if it was not resolved
    /// @param clOrdId the request's `ClOrdID`
    /// @param origClOrdId the request's `OrigClOrdID`
    /// @param reason the reject text, or `null`
    static void fill(final MutableOeCancelRejectView view, final boolean cancelReplaceRequest,
                     final int cxlRejReason, final @Nullable MutableOrderContext order,
                     final String clOrdId, final String origClOrdId, final @Nullable String reason) {
        view.set(order != null ? Long.toString(order.orderId()) : UNKNOWN_ORDER_ID,
                clOrdId, origClOrdId, statusOf(order), !cancelReplaceRequest, cxlRejReason, reason);
    }

    /// Returns the name of the id a request must carry for the venue to answer it with an
    /// `OrderCancelReject`, if it is missing: both `ClOrdID` and `OrigClOrdID` are required on
    /// a 35=9. A cancel or cancel/replace request lacking one is answered with a
    /// `BusinessMessageReject` naming it instead.
    ///
    /// @param clOrdId the request's `ClOrdID`, or `null`
    /// @param origClOrdId the request's `OrigClOrdID`, or `null`
    /// @return `"ClOrdID (11)"` or `"OrigClOrdID (41)"`, or `null` if both are present
    static @Nullable String missingId(final @Nullable String clOrdId, final @Nullable String origClOrdId) {
        if (clOrdId == null || clOrdId.isEmpty()) {
            return "ClOrdID (11)";
        }
        if (origClOrdId == null || origClOrdId.isEmpty()) {
            return "OrigClOrdID (41)";
        }
        return null;
    }

    /// The current status of the targeted order, from what its context records: suspended;
    /// cancelled or expired (once the venue has reported it); open with or without fills; or
    /// filled. The context of an order stays in the store after the order ends, so a request
    /// against a cancelled or expired order still resolves it.
    ///
    /// @param order the order's context, or `null` if the order is unknown
    /// @return the status to report
    static OeOrdStatus statusOf(final @Nullable MutableOrderContext order) {
        if (order == null) {
            return OeOrdStatus.REJECTED;
        }
        if (order.closedStatus() == MutableOrderContext.CLOSED_CANCELLED) {
            return OeOrdStatus.CANCELLED;
        }
        if (order.closedStatus() == MutableOrderContext.CLOSED_EXPIRED) {
            return OeOrdStatus.EXPIRED;
        }
        if (order.isSuspended()) {
            return OeOrdStatus.SUSPENDED;
        }
        final long cumQty = order.cumQty();
        if (order.leavesQty() > 0) {
            return cumQty > 0 ? OeOrdStatus.PARTIALLY_FILLED : OeOrdStatus.NEW;
        }
        return cumQty > 0 ? OeOrdStatus.FILLED : OeOrdStatus.CANCELLED;
    }
}
