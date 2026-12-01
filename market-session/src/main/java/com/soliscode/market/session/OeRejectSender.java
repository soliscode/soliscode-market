/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.MutableOeRejectView;
import com.soliscode.market.session.fixoe.OeNumericCodes;
import com.soliscode.market.session.fixoe.OeSessionDialects;

import uk.co.real_logic.artio.session.Session;

/// The rejects [ArtioMarketAcceptor] sends: `ExecutionReport` rejects, `OrderCancelReject`,
/// `QuoteStatusReport` refusals and `BusinessMessageReject`. Moved out of the acceptor unchanged
/// (T-0375).
final class OeRejectSender {

    private static final Logger LOG = LoggerFactory.getLogger(OeRejectSender.class);

    private static final int BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE = 3;
    private static final int BUSINESS_REJECT_CONDITIONALLY_REQUIRED_FIELD_MISSING = 5;
    private static final long MSG_TYPE_ORDER_CANCEL_REQUEST  = 'F';
    private static final long MSG_TYPE_ORDER_CANCEL_REPLACE  = 'G';

    private final OeOutboundSender oeSender;

    OeRejectSender(final OeOutboundSender oeSenderArg) {
        this.oeSender = oeSenderArg;
    }

    /// Builds + sends `ExecutionReport ExecType=8 (Rejected)` echoing the inbound order's identifying
    /// fields (a QuoteResponse's QuoteRespID as ClOrdID, T-0308). Allocates a new encoder per call
    /// (reject path is off the hot path; allocation cost is acceptable).
    void sendOrderReject(final Session session, final long orderId,
                                 final int ordRejReason, final String reason,
                                 final InboundOrderContext ctx) {
        try {
            // A fresh view per reject: rejects come from more than one thread and are off the
            // hot path (the pre-plugin code allocated an encoder here).
            MutableOeExecReportView er = new MutableOeExecReportView();
            er.orderId(orderId);
            er.execId("0");
            er.execType(OeExecType.REJECTED);
            er.ordStatus(OeOrdStatus.REJECTED);
            if (ctx.clOrdId != null) {
                er.clOrdId(ctx.clOrdId);
            }
            if (ctx.symbol != null) {
                er.symbol(ctx.symbol);
            }
            // Side is required on an ExecutionReport. The dialect echoes the request's when it can, and
            // otherwise writes its own value, so a reject for a side-less inbound (e.g. a
            // QuoteRequest mis-sent to the order-entry port) still reaches the participant.
            int rawSide = ctx.side >= '0' && ctx.side <= '9' ? ctx.side - '0' : ctx.side;
            if (ctx.side < '0') {
                rawSide = 0; // T-0182: a control byte is not the digit of its number
            }
            if (ctx.sideLength > 1 && isFixt(session)) {
                rawSide = 0; // T-0182: not its first character, which FIX 4.4 repeats
            }
            er.side(OeNumericCodes.side(rawSide), rawSide);
            if (reason != null && !reason.isEmpty()) {
                er.text(reason);
            }
            // OrdRejReason (103) is always emitted on a reject ER: 0 is the FIX "Broker /
            // Exchange option" generic reason, the correct code when the session-side check
            // carries only a Text reason.
            er.ordRejReason(ordRejReason);
            final long pos = oeSender.sendExecutionReport(session, er);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on reject ER rc={} session={}",
                        pos, session.compositeKey());
            }
        } catch (final RuntimeException e) {
            LOG.error("Failed to send order reject session={} orderId={}",
                    session.compositeKey(), orderId, e);
        }
    }

    /// T-0288: sends `QuoteStatusReport (35=AI)` for a refused `Quote (35=S)` or `QuoteCancel`
    /// ([RfqStatusRefusals#quoteRefused]).
    void sendQuoteReject(final Session session, final String quoteReqId, final @Nullable String quoteId,
                                 final @Nullable String symbol, final int quoteStatus, final String reason) {
        try {
            final long pos = oeSender.sendEncoded(session,
                    RfqStatusRefusals.quoteRefused(quoteReqId, quoteId, symbol, quoteStatus, reason));
            if (pos < 0L) {
                LOG.warn("Artio backpressure on quote reject rc={} session={}", pos, session.compositeKey());
            }
        } catch (final RuntimeException e) {
            LOG.error("Failed to send quote reject session={} quoteReqId={}", session.compositeKey(), quoteReqId, e);
        }
    }

    /// Builds + sends `OrderCancelReject (35=9)` for a rejected cancel or cancel/replace
    /// request (T-0214): `CxlRejResponseTo` from the rejected message's type, the translator's
    /// reason code, and the targeted order's id and status when it was resolved
    /// ([CancelRejects]).
    ///
    /// `ClOrdID` and `OrigClOrdID` are both required on a 35=9. A cancel or cancel/replace
    /// request that lacks either is answered with a `BusinessMessageReject (35=j)`,
    /// `BusinessRejectReason = 5` (conditionally required field missing), naming the missing
    /// field. For any other message type rejected through this path (mass cancel, RFQ) with
    /// an id missing, nothing is sent, as before.
    void sendCancelReject(final Session session, final long messageType, final int cxlRejReason,
                                  final @Nullable MutableOrderContext order, final String reason,
                                  final InboundOrderContext ctx) {
        try {
            final boolean cancelReplace = messageType == MSG_TYPE_ORDER_CANCEL_REPLACE;
            final String clOrdId = ctx.clOrdId;
            final String origClOrdId = ctx.origClOrdId;
            if (clOrdId == null || clOrdId.isEmpty() || origClOrdId == null || origClOrdId.isEmpty()) {
                final String missing = CancelRejects.missingId(clOrdId, origClOrdId);
                if (cancelReplace || messageType == MSG_TYPE_ORDER_CANCEL_REQUEST) {
                    sendBusinessMessageReject(session, ArtioMarketAcceptor.msgTypeToString(messageType),
                            BUSINESS_REJECT_CONDITIONALLY_REQUIRED_FIELD_MISSING,
                            missing + " is required; request rejected: " + reason);
                } else {
                    LOG.error("Cannot send cancel reject without ClOrdID and OrigClOrdID session={} reason={}",
                            session.compositeKey(), reason);
                }
                return;
            }
            // A fresh view per reject: rejects come from more than one thread, off the hot path.
            MutableOeCancelRejectView ocr = new MutableOeCancelRejectView();
            CancelRejects.fill(ocr, cancelReplace, cxlRejReason, order, clOrdId, origClOrdId, reason);
            final long pos = oeSender.sendOrderCancelReject(session, ocr);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on cancel reject rc={} session={}",
                        pos, session.compositeKey());
            }
        } catch (final RuntimeException e) {
            LOG.error("Failed to send cancel reject session={}", session.compositeKey(), e);
        }
    }

    /// Sends a `BusinessMessageReject (35=j)` on the given session.
    /// T-0129 slice 4c2g — used when an application message arrives on
    /// a drop-copy session. RefMsgType (372) carries the rejected
    /// message type (single ASCII char form, e.g. "D" for
    /// NewOrderSingle); BusinessRejectReason (380) = 3
    /// (UNSUPPORTED_MESSAGE_TYPE).
    void sendBusinessMessageReject(final Session session, final long messageType,
                                            final String reason) {
        sendBusinessMessageReject(session, ArtioMarketAcceptor.msgTypeToString(messageType), reason);
    }

    /// Sends a `BusinessMessageReject (35=j)` echoing `refMsgType` (372)
    /// with `BusinessRejectReason (380) = 3 (UnsupportedMessageType)`.
    void sendBusinessMessageReject(final Session session, final String refMsgType,
                                            final String reason) {
        sendBusinessMessageReject(session, refMsgType, BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE, reason);
    }

    /// Sends a `BusinessMessageReject (35=j)` echoing `refMsgType` (372) with the given
    /// `BusinessRejectReason (380)`.
    void sendBusinessMessageReject(final Session session, final String refMsgType,
                                            final int businessRejectReason, final String reason) {
        MutableOeRejectView reject = new MutableOeRejectView();
        reject.set(refMsgType, businessRejectReason, reason);
        final long pos = oeSender.sendBusinessReject(session, reject);
        warnIfBackPressured(pos, session);
    }

    /// T-0181: sends a drop-copy session's `BusinessMessageReject (35=j)` (380 = 3) in drop copy's own
    /// FIX 4.4 dialect (T-0182: the default can be another version's). Drop-copy session ids overlap
    /// the order-entry sessions', so its dialect is never looked up by id.
    ///
    /// @param session the drop-copy session
    /// @param messageType the refused message's type
    /// @param reason the `Text (58)`
    void sendDropCopyBusinessMessageReject(final Session session, final long messageType, final String reason) {
        MutableOeRejectView reject = new MutableOeRejectView();
        reject.set(ArtioMarketAcceptor.msgTypeToString(messageType), BUSINESS_REJECT_UNSUPPORTED_MESSAGE_TYPE,
                reason);
        warnIfBackPressured(oeSender.sendBusinessReject(session, reject, oeSender.dialects().dropCopyDialect()),
                session);
    }

    private boolean isFixt(final Session session) {
        OeSessionDialects.Dialect dialect = oeSender.dialects().forSession(session.id());
        return dialect != null && dialect.isFixt();
    }

    private static void warnIfBackPressured(final long pos, final Session session) {
        if (pos < 0L) {
            LOG.warn("Backpressure sending BusinessMessageReject rc={} session={}",
                    pos, session.compositeKey());
        }
    }
}
