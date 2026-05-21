package com.soliscode.market.session;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MassCancelRejectReason;
import quickfix.field.MassCancelRequestType;
import quickfix.field.MassCancelResponse;
import quickfix.field.MsgType;
import quickfix.field.OrderID;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TotalAffectedOrders;
import quickfix.field.TransactTime;

/// Builds `OrderMassCancelReport (35=r)` responses to a participant's
/// `OrderMassCancelRequest (35=q)`. Per FIX 4.4 §6.5: every 35=q is
/// answered by exactly one 35=r summarising what happened (per-order
/// `ExecutionReport` `ExecType=4 (Canceled)` events flow separately on
/// the same outbound path).
///
/// Reuses the existing `Message` construction style from
/// `ExecutionReportBuilder` — plain `quickfix.Message` with
/// per-field setters; QFJ rebuilds the envelope (BeginString, MsgType,
/// SenderCompID, TargetCompID, MsgSeqNum, SendingTime, CheckSum) on
/// `Session.sendToTarget(...)`.
///
/// Thread safety: stateless; safe to share. All inputs are immutable
/// or owned by the calling thread for the duration of the build.
public final class OrderMassCancelReportBuilder {

    /// FIX 4.4 `MassCancelResponse` (tag 531) values.
    public static final char RESPONSE_REJECTED                 = '0';
    /// Cancelled orders for a single security.
    public static final char RESPONSE_CANCEL_ORDERS_FOR_SECURITY = '1';
    /// Cancelled all orders.
    public static final char RESPONSE_CANCEL_ALL_ORDERS        = '7';

    /// FIX 4.4 `MassCancelRejectReason` (tag 532) values.
    public static final int REJECT_NOT_SUPPORTED          = 0;
    /// Invalid or unknown security.
    public static final int REJECT_INVALID_OR_UNKNOWN_SEC = 1;
    /// Catch-all.
    public static final int REJECT_OTHER                  = 99;

    /// Creates a builder. The class is stateless; one instance suffices.
    public OrderMassCancelReportBuilder() {}

    /// Builds an acknowledgement 35=r reporting the requested scope was
    /// applied to `affectedOrders` orders.
    ///
    /// @param clOrdId            ClOrdID echoed from the inbound 35=q
    ///                           (FIX 4.4 §6.5 — required on 35=r)
    /// @param massCancelResponse one of [#RESPONSE_CANCEL_ORDERS_FOR_SECURITY]
    ///                           or [#RESPONSE_CANCEL_ALL_ORDERS]
    /// @param affectedOrders     count of orders that were cancelled
    /// @param symbol             optional echoed symbol; required for
    ///                           per-security scope
    /// @return the FIX `OrderMassCancelReport (35=r)` message
    public Message buildAck(final String clOrdId,
                            final char massCancelResponse,
                            final int affectedOrders,
                            final @Nullable String symbol) {
        return buildAck(clOrdId, massCancelResponse, affectedOrders, symbol, null);
    }

    /// Overload that adds a `Text (58)` note to the acknowledgement —
    /// used by T-0041's `CONFIRMED` semantics when the
    /// `confirmation-timeout-seconds` deadline fires before all
    /// per-order ER=4 reports arrive.
    ///
    /// @param clOrdId            ClOrdID echoed from the inbound 35=q
    /// @param massCancelResponse one of [#RESPONSE_CANCEL_ORDERS_FOR_SECURITY]
    ///                           or [#RESPONSE_CANCEL_ALL_ORDERS]
    /// @param affectedOrders     count of orders to report
    /// @param symbol             optional echoed symbol
    /// @param text               optional `Text (58)` note; emitted
    ///                           verbatim when non-null
    /// @return the FIX `OrderMassCancelReport (35=r)` message
    public Message buildAck(final String clOrdId,
                            final char massCancelResponse,
                            final int affectedOrders,
                            final @Nullable String symbol,
                            final @Nullable String text) {
        Message report = baseMessage(clOrdId, requestTypeFromResponse(massCancelResponse), symbol);
        report.setChar(MassCancelResponse.FIELD, massCancelResponse);
        report.setInt(TotalAffectedOrders.FIELD, affectedOrders);
        if (text != null) {
            report.setString(Text.FIELD, text);
        }
        return report;
    }

    /// Builds a rejection 35=r explaining why the inbound 35=q was not
    /// honoured.
    ///
    /// @param clOrdId             ClOrdID echoed from the inbound 35=q
    /// @param massCancelRequestType the request scope that was rejected
    ///                              (echoed back per FIX 4.4 §6.5)
    /// @param rejectReason        one of [#REJECT_NOT_SUPPORTED],
    ///                            [#REJECT_INVALID_OR_UNKNOWN_SEC],
    ///                            or [#REJECT_OTHER]
    /// @param text                human-readable explanation in tag 58
    /// @param symbol              optional echoed symbol
    /// @return the FIX `OrderMassCancelReport (35=r)` reject message
    public Message buildReject(final String clOrdId,
                               final char massCancelRequestType,
                               final int rejectReason,
                               final String text,
                               final @Nullable String symbol) {
        Message report = baseMessage(clOrdId, massCancelRequestType, symbol);
        report.setChar(MassCancelResponse.FIELD, RESPONSE_REJECTED);
        report.setInt(MassCancelRejectReason.FIELD, rejectReason);
        report.setInt(TotalAffectedOrders.FIELD, 0);
        report.setString(Text.FIELD, text);
        return report;
    }

    private static Message baseMessage(final String clOrdId, final char massCancelRequestType,
                                        final @Nullable String symbol) {
        Message report = new Message();
        report.getHeader().setField(new MsgType("r"));
        // OrderID (37) is required by FIX 4.4 even on the report; no
        // single order is being identified, so emit "NONE" per common
        // venue practice (matches OrderCancelReject behaviour for
        // unknown-target rejections).
        report.setString(OrderID.FIELD, "NONE");
        report.setString(ClOrdID.FIELD, clOrdId);
        report.setChar(MassCancelRequestType.FIELD, massCancelRequestType);
        if (symbol != null) {
            report.setString(Symbol.FIELD, symbol);
        }
        report.setUtcTimeStamp(TransactTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        return report;
    }

    /// Maps the chosen [MassCancelResponse] back to the corresponding
    /// `MassCancelRequestType` for the echoed tag 530. The mapping is
    /// the identity for both currently-supported scopes
    /// (`CancelOrdersForASecurity = 1`, `CancelAllOrders = 7`).
    private static char requestTypeFromResponse(final char response) {
        return response;
    }
}
