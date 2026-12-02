/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RefusalReason;
import com.soliscode.market.api.fixoe.spi.OeCodes;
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
/// Feature 042: public, so that each order-entry protocol answers with the same content.
///
/// Thread safety: stateless.
public final class CancelRejects {

    /// `OrderID` reported when the request's order is unknown.
    public static final String UNKNOWN_ORDER_ID = "NONE";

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
    public static void fill(final MutableOeCancelRejectView view, final boolean cancelReplaceRequest,
                     final int cxlRejReason, final @Nullable MutableOrderContext order,
                     final String clOrdId, final String origClOrdId, final @Nullable String reason) {
        view.set(order != null ? Long.toString(order.orderId()) : UNKNOWN_ORDER_ID,
                clOrdId, origClOrdId, statusOf(order), !cancelReplaceRequest, cxlRejReason, reason);
    }

    /// T-0219 — The cancel reject reason for a refusal by the matching engine: too late when
    /// the order is no longer open there, otherwise "other" with the cause in the text.
    ///
    /// @param reason why the matching engine refused the request
    /// @return the canonical cancel reject reason
    static int cxlRejReasonFor(final RefusalReason reason) {
        return reason == RefusalReason.ORDER_NOT_OPEN ? OeCodes.CXL_REJ_TOO_LATE : OeCodes.CXL_REJ_OTHER;
    }

    /// T-0219 — The reject text for a refusal by the matching engine.
    ///
    /// @param reason why the matching engine refused the request
    /// @return the text to send
    static String textFor(final RefusalReason reason) {
        return switch (reason) {
            case ORDER_NOT_OPEN -> "Order already terminal";
            case AUCTION_FREEZE -> "Auction freeze in effect";
            case UNCROSSING -> "Book frozen during uncrossing";
            case ORDER_TYPE_CHANGE -> "OrdType cannot be changed via cancel/replace";
            case QUANTITY_NOT_ABOVE_FILLED -> "OrderQty must exceed the quantity already filled";
            case TRADING_STATE -> "Cancel/replace not accepted in the current trading state";
            case PRICE_LEVEL_LIMIT -> "Price level limit reached";
            case ORDER_CAPACITY -> "Order capacity reached";
            case BOOK_INVARIANT -> "Request refused: venue order book check";
            case COMMAND_RANGE -> "Request refused: the matching shard takes no more requests (command range used up)";
            case NONE, OTHER -> "Request refused";
        };
    }

    /// Returns the name of the id a request must carry for the venue to answer it with an
    /// `OrderCancelReject`, if it is missing: both `ClOrdID` and `OrigClOrdID` are required on
    /// a 35=9. A cancel or cancel/replace request lacking one is answered with a
    /// `BusinessMessageReject` naming it instead.
    ///
    /// @param clOrdId the request's `ClOrdID`, or `null`
    /// @param origClOrdId the request's `OrigClOrdID`, or `null`
    /// @return `"ClOrdID (11)"` or `"OrigClOrdID (41)"`, or `null` if both are present
    public static @Nullable String missingId(final @Nullable String clOrdId, final @Nullable String origClOrdId) {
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
    public static OeOrdStatus statusOf(final @Nullable MutableOrderContext order) {
        if (order == null) {
            return OeOrdStatus.REJECTED;
        }
        if (order.closedStatus() == MutableOrderContext.CLOSED_CANCELLED) {
            return OeOrdStatus.CANCELLED;
        }
        if (order.closedStatus() == MutableOrderContext.CLOSED_EXPIRED) {
            return OeOrdStatus.EXPIRED;
        }
        if (order.closedStatus() == MutableOrderContext.CLOSED_REJECTED) {
            return OeOrdStatus.REJECTED;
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
