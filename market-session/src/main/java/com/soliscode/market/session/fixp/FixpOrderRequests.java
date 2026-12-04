/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.OrderEntryCore;
import com.soliscode.market.session.OrderEntryOrigin;

/// The FIXP request handler (Feature 042 design §4.1, §5; T-0433): each application message the
/// throttle lets through or releases is read in place as its order-entry view ([SbeRequestViews])
/// and handed to the order-entry core the FIX path shares, with the session's origin and a
/// [FixpRejectSink] that answers in the venue's SBE schema. The core runs every check FIX runs,
/// pre-trade validation and the throttle's step 11 (Feature 027 RL-12) among them, so a request
/// gets on FIXP the outcome it gets on FIX (APP-2, APP-3).
///
/// - A template that is not a request gets [UnsupportedMessageReject]'s BusinessMessageReject
///   (APP-5).
/// - A request whose block is shorter than its template's is a decoding error: the connection is
///   ended (Terminate, UnspecifiedError, `Decoding error: block length`, design §9) and the message
///   not accepted, whether it arrived or the throttle rejects it.
/// - A reject the store could not take leaves the message not accepted ([FixpSession#refused]).
///
/// It is also the acceptor's [FixpThrottleReplies]: a request the throttle rejects gets the reject
/// its FIX counterpart gets ([OrderEntryCore#rejectThrottled]), and one the catalog does not enable
/// the BusinessMessageReject FIX's gate sends.
///
/// Thread safety: none; on the acceptor's thread, the order-entry library poller's. A request
/// applied allocates nothing here; the core allocates what it allocates for FIX (design §8).
public final class FixpOrderRequests implements FixpApplicationHandler, FixpThrottleReplies {

    /// The Terminate text for a request whose block is shorter than its template's.
    public static final String BLOCK_TOO_SHORT = "Decoding error: block length";

    private static final Logger LOG = LoggerFactory.getLogger(FixpOrderRequests.class);

    /// The type a throttled mass cancel with none is reported with (Feature 042 §5.3).
    private static final char NO_TYPE_REPORTED = '7';

    private final OrderEntryCore core;
    private final SbeRequestViews views = new SbeRequestViews();
    private final FixpRejectSink rejects = new FixpRejectSink(new SbeReportEncoder());
    private final UnsupportedMessageReject unsupported = new UnsupportedMessageReject();

    /// Creates the handler.
    ///
    /// @param coreArg the order-entry core
    ///     ([com.soliscode.market.session.ArtioMarketAcceptor#orderEntryCore])
    public FixpOrderRequests(final OrderEntryCore coreArg) {
        this.core = coreArg;
    }

    @Override
    public void onMessage(final FixpSession session, final long seqNo, final int templateId,
            final DirectBuffer buffer, final int offset, final int length) {
        OrderEntryOrigin origin = session.origin();
        if (origin == null) {
            // no registration: nothing is applied without one, and the connection is ending
            session.refused(seqNo);
            return;
        }
        if (!wrapped(session, seqNo, templateId, buffer, offset, length)) {
            return;
        }
        FixpRejectSink r = rejects.begin(session, seqNo, views);
        core.clientSequence(seqNo); // T-0543: in the request's log entry
        String missing = missingRequired(templateId);
        boolean stored = true;
        if (missing != null) {
            // FIX's dictionary refuses such a request before the translator sees it
            r.rejectRequired(missing);
        } else {
            stored = apply(templateId, origin, r);
        }
        if (r.failed() || !stored) {
            // its own reject or report was not stored: not accepted, so that its resend is taken. The
            // session's storeFailed() is not asked: another report may have set it, after this
            // request's answer was stored, and the resend would be answered again.
            session.refused(seqNo);
        }
    }

    /// Applies a request.
    ///
    /// @return `false` when its own immediate report was not stored
    private boolean apply(final int templateId, final OrderEntryOrigin origin, final FixpRejectSink r) {
        switch (templateId) {
            case SbeRequestViews.NEW_ORDER_SINGLE -> core.newOrder(views.order(), origin, r);
            case SbeRequestViews.ORDER_CANCEL_REQUEST -> core.cancel(views.cancel(), origin, r);
            case SbeRequestViews.ORDER_CANCEL_REPLACE_REQUEST -> core.cancelReplace(views.order(), origin, r);
            default -> {
                return core.massCancel(views.massCancel(), origin, r);
            }
        }
        return true;
    }

    /// The field a request lacks that FIX 4.4's dictionary requires (and so refuses before the
    /// translator): every request's ClOrdID; a new order's, a cancel's and a replace's Side; a new
    /// order's and a replace's OrdType; a mass cancel's MassCancelRequestType. A missing OrigClOrdID is
    /// the shared core's to refuse, as it is on FIX.
    ///
    /// @return its name and tag, or `null`
    private @Nullable String missingRequired(final int templateId) {
        if (views.clOrdId().length() == 0) {
            return "ClOrdID (11)";
        }
        if (templateId == SbeRequestViews.ORDER_MASS_CANCEL_REQUEST) {
            return views.massCancelRequestType() == 0 ? "MassCancelRequestType (530)" : null;
        }
        if (!views.hasSide()) {
            return "Side (54)";
        }
        if (templateId != SbeRequestViews.ORDER_CANCEL_REQUEST && !views.order().hasOrderType()) {
            return "OrdType (40)";
        }
        return null;
    }

    /// Wraps the request, or answers a frame that is not one.
    ///
    /// @return whether it is a request, wrapped
    private boolean wrapped(final FixpSession session, final long seqNo, final int templateId,
            final DirectBuffer buffer, final int offset, final int length) {
        return switch (views.wrap(templateId, buffer, offset)) {
            case UNKNOWN -> {
                unsupported.onMessage(session, seqNo, templateId, buffer, offset, length);
                yield false;
            }
            case SHORT -> {
                session.refused(seqNo);
                terminateShort(session, seqNo, templateId);
                yield false;
            }
            case OK -> true;
        };
    }

    private static void terminateShort(final FixpSession session, final long seqNo, final int templateId) {
        LOG.warn("FIXP {}: message {} (template {}) has a block shorter than its template's", session.compId(), seqNo,
                templateId);
        FixpConnection connection = session.connection();
        if (connection != null) {
            connection.terminate(BLOCK_TOO_SHORT);
        }
    }

    @Override
    public boolean reject(final FixpSession session, final long seqNo, final int templateId,
            final DirectBuffer buffer, final int offset, final int length, final String text) {
        OrderEntryOrigin origin = session.origin();
        SbeRequestViews.Wrap wrap = views.wrap(templateId, buffer, offset);
        if (wrap == SbeRequestViews.Wrap.SHORT) {
            // a decoding error as on the arrival path: the connection ends, the message not accepted
            terminateShort(session, seqNo, templateId);
            return false;
        }
        if (origin == null || wrap != SbeRequestViews.Wrap.OK) {
            // the throttle counts only the requests (Rule THR-1); anything else is refused as unsupported
            return unsupported.reject(session, seqNo, templateId, text);
        }
        FixpRejectSink r = rejects.begin(session, seqNo, views);
        // 0 is a mass cancel with no type (template 4's null value), which is reported with 7. On FIX
        // it can be the byte that was sent, so the core makes up none (Rule MC-4).
        char type = views.massCancelRequestType();
        OrderEntryCore.ThrottledReject sent = core.rejectThrottled(FixpOrderEntry.messageType(templateId),
                views.clOrdId(), views.origClOrdId(), type != 0 ? type : NO_TYPE_REPORTED, origin, r, text);
        // its own result, as in onMessage: a store failure of another report only ends the connection
        return !r.failed() && sent != OrderEntryCore.ThrottledReject.NOT_STORED;
    }

    @Override
    public boolean unsupported(final FixpSession session, final long seqNo, final int templateId,
            final String text) {
        return unsupported.reject(session, seqNo, templateId, text);
    }

    @Override
    public void warn(final FixpSession session, final String text) {
        LOG.warn("FIXP {}: rate-limit warning, not sent (the binary schema has no message for it): {}",
                session.compId(), text);
    }
}
