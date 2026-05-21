package com.soliscode.market.admin.fix;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;

import quickfix.Message;
import quickfix.field.ClOrdID;
import quickfix.field.MassActionRejectReason;
import quickfix.field.MassActionResponse;
import quickfix.field.MassActionScope;
import quickfix.field.MassActionType;
import quickfix.field.MsgType;
import quickfix.field.Symbol;
import quickfix.field.Text;
import quickfix.field.TransactTime;

/// Builds `OrderMassActionReport (35=BZ)` responses to admin
/// `OrderMassActionRequest (35=CA)` per FIX 4.4 SP1+.
///
/// Used by `AdminFIXHandler.handleMassAction` to acknowledge or reject
/// admin-driven mass-action requests (suspend / release / cancel).
/// Routes through to the existing kill-switch infrastructure
/// (`AdminCommandType.KILL_SWITCH_*`, `SUSPEND_PARTICIPANT`,
/// `UNSUSPEND_PARTICIPANT`) — see T-0029 BOARD reuse map.
///
/// **No QFJ-supplied message class.** FIX 4.4 SP1+ messages are not in
/// the FIX 4.4 dictionary jar, so we build the wire message from a
/// raw [Message] with explicit setters for tags 1373 / 1374 / 1375 /
/// 1376 / 1003. This matches the pattern used by
/// [com.soliscode.market.session.OrderMassCancelReportBuilder] for the
/// 35=q / 35=r path.
///
/// Thread safety: stateless; safe to share.
public final class OrderMassActionReportBuilder {

    /// `MassActionResponse` (tag 1375) values per FIX 4.4 SP1+.
    public static final char RESPONSE_REJECTED  = '0';
    /// Mass action accepted (in-flight); per-order ER=4 reports follow.
    public static final char RESPONSE_ACCEPTED  = '1';
    /// Mass action completed (terminal — kill-switch fully applied).
    public static final char RESPONSE_COMPLETED = '2';

    /// `MassActionRejectReason` (tag 1376) values per FIX 4.4 SP1+.
    public static final int REJECT_NOT_SUPPORTED            = 0;
    /// Catch-all reject reason.
    public static final int REJECT_OTHER                    = 99;
    /// Invalid or unknown security (when scope=1 with an unknown symbol).
    public static final int REJECT_INVALID_OR_UNKNOWN_SEC   = 1;
    /// Insufficient permissions for the admin action.
    public static final int REJECT_INSUFFICIENT_PERMISSIONS = 4;

    /// Creates a builder. Stateless; one instance suffices.
    public OrderMassActionReportBuilder() {}

    /// Builds an acknowledgement 35=BZ.
    ///
    /// @param clOrdId          ClOrdID echoed from the inbound 35=CA
    ///                         (FIX 4.4 SP1 — required on 35=BZ)
    /// @param massActionType   `MassActionType (1373)` echo (1=Suspend,
    ///                         2=Release, 3=Cancel)
    /// @param massActionScope  `MassActionScope (1374)` echo
    /// @param massActionResponse `MassActionResponse (1375)` —
    ///                         [#RESPONSE_ACCEPTED] or [#RESPONSE_COMPLETED]
    /// @param symbol           optional echoed symbol when scope=1
    /// @return the FIX 35=BZ message
    public Message buildAck(final String clOrdId,
                            final char massActionType,
                            final int massActionScope,
                            final char massActionResponse,
                            final @Nullable String symbol) {
        Message report = baseMessage(clOrdId, massActionType, massActionScope, symbol);
        report.setChar(MassActionResponse.FIELD, massActionResponse);
        return report;
    }

    /// Builds a rejection 35=BZ with the supplied reject reason and
    /// human-readable text.
    ///
    /// @param clOrdId         ClOrdID echoed from the inbound 35=CA
    /// @param massActionType  `MassActionType (1373)` echo
    /// @param massActionScope `MassActionScope (1374)` echo
    /// @param rejectReason    `MassActionRejectReason (1376)` value
    /// @param text            human-readable explanation in tag 58
    /// @param symbol          optional echoed symbol
    /// @return the FIX 35=BZ reject message
    public Message buildReject(final String clOrdId,
                               final char massActionType,
                               final int massActionScope,
                               final int rejectReason,
                               final String text,
                               final @Nullable String symbol) {
        Message report = baseMessage(clOrdId, massActionType, massActionScope, symbol);
        report.setChar(MassActionResponse.FIELD, RESPONSE_REJECTED);
        report.setInt(MassActionRejectReason.FIELD, rejectReason);
        report.setString(Text.FIELD, text);
        return report;
    }

    private static Message baseMessage(final String clOrdId, final char massActionType,
                                        final int massActionScope, final @Nullable String symbol) {
        Message report = new Message();
        report.getHeader().setField(new MsgType("BZ"));
        report.setString(ClOrdID.FIELD, clOrdId);
        report.setChar(MassActionType.FIELD, massActionType);
        report.setInt(MassActionScope.FIELD, massActionScope);
        if (symbol != null) {
            report.setString(Symbol.FIELD, symbol);
        }
        report.setUtcTimeStamp(TransactTime.FIELD, LocalDateTime.now(ZoneOffset.UTC));
        return report;
    }
}
