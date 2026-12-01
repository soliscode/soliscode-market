/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.api.fixoe.spi.OeExecType;
import com.soliscode.market.api.fixoe.spi.OeOrdStatus;
import com.soliscode.market.session.CancelRejects;
import com.soliscode.market.session.MutableOrderContext;
import com.soliscode.market.session.OrderEntrySink;
import com.soliscode.market.session.RejectSink;
import com.soliscode.market.session.fixoe.MutableOeCancelRejectView;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;
import com.soliscode.market.session.fixoe.OeNumericCodes;

/// A FIXP session's [RejectSink] (Feature 042 design §4.1, tech design decision 8): the order-entry
/// core's refusals of one request, written in the venue's SBE schema as FIX's
/// `SessionRejectionCallback` writes them in FIX 4.4, and stored as the session layer's own messages
/// (no journal shard, design §3.6).
///
/// - An order reject: ExecutionReport, ExecType and OrdStatus Rejected, ExecID `0`, echoing the
///   request's ClOrdID, Symbol and Side (Buy when it had none), with the OrdRejReason and the text.
/// - A cancel reject: OrderCancelReject with the reason, the order's id and status when the venue
///   resolved it ([CancelRejects]), echoing ClOrdID and OrigClOrdID. A cancel or a replace lacking
///   either gets a BusinessMessageReject (BusinessRejectReason 5, conditionally required field
///   missing) naming it. A mass cancel is never refused through this path.
/// - A business reject: BusinessMessageReject, with the reason, the request's id and the text.
///
/// A reject the store could not take (the store failed, which ends the connection) is remembered
/// ([#failed]), so that its request is not accepted and its resend is taken (design §3.3, §9).
///
/// Thread safety: none; one per request handler, on the acceptor's thread. A reject allocates (as
/// FIX's does); the steady state, a request applied, does not.
final class FixpRejectSink implements RejectSink {

    /// BusinessRejectReason 5, conditionally required field missing.
    static final int CONDITIONALLY_REQUIRED_FIELD_MISSING = 5;

    private static final Logger LOG = LoggerFactory.getLogger(FixpRejectSink.class);

    private final SbeReportEncoder encoder;
    private final UnsafeBuffer frame = new UnsafeBuffer(new byte[FixpSettings.MAX_FRAME_BYTES]);
    private final MutableOeExecReportView orderReject = new MutableOeExecReportView();
    private final MutableOeCancelRejectView cancelReject = new MutableOeCancelRejectView();
    private @Nullable FixpSession session;
    private long seqNo;
    private int templateId;
    private CharSequence clOrdId = "";
    private CharSequence origClOrdId = "";
    private CharSequence symbol = "";
    private int side;
    private boolean failed;

    /// Creates the sink.
    ///
    /// @param encoderArg writes the rejects
    FixpRejectSink(final SbeReportEncoder encoderArg) {
        this.encoder = encoderArg;
    }

    /// Starts on a request: its rejects go to `sessionArg`, echoing what `views` last wrapped.
    ///
    /// @param sessionArg the configured session
    /// @param seqNoArg the request's FIXP number
    /// @param views the request
    /// @return this
    FixpRejectSink begin(final FixpSession sessionArg, final long seqNoArg, final SbeRequestViews views) {
        this.session = sessionArg;
        this.seqNo = seqNoArg;
        this.templateId = views.templateId();
        this.clOrdId = views.clOrdId();
        this.origClOrdId = views.origClOrdId();
        this.symbol = views.symbol();
        this.side = views.side();
        this.failed = false;
        return this;
    }

    /// Returns whether a reject of this request was not stored.
    ///
    /// @return whether one was not
    boolean failed() {
        return failed;
    }

    @Override
    public void rejectOrder(final long orderId, final String reason) {
        rejectOrderWithReason(orderId, 0, reason);
    }

    @Override
    public void rejectOrderWithReason(final long orderId, final int ordRejReason, final String reason) {
        FixpSession current = current();
        LOG.warn("Order rejected session=FIXP {} seqNo={} orderId={} ordRejReason={} reason={}", current.compId(),
                seqNo, orderId, ordRejReason, reason);
        MutableOeExecReportView er = orderReject;
        er.reset();
        er.orderId(orderId);
        er.execId("0");
        er.execType(OeExecType.REJECTED);
        er.ordStatus(OeOrdStatus.REJECTED);
        if (clOrdId.length() > 0) {
            er.clOrdId(clOrdId);
        }
        if (symbol.length() > 0) {
            er.symbol(symbol);
        }
        // the request's; the encoder writes Buy for one it cannot write, as on FIX 4.4
        er.side(OeNumericCodes.side(side), side);
        if (!reason.isEmpty()) {
            er.text(reason);
        }
        er.ordRejReason(ordRejReason);
        store(encoder.executionReport(er, false, frame, 0));
    }

    @Override
    public void rejectCancel(final String reason) {
        rejectCancel(OeCodes.CXL_REJ_OTHER, null, reason);
    }

    @Override
    public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order, final String reason) {
        FixpSession current = current();
        LOG.warn("Cancel rejected session=FIXP {} seqNo={} cxlRejReason={} reason={}", current.compId(), seqNo,
                cxlRejReason, reason);
        String requestId = clOrdId.toString();
        String origId = origClOrdId.toString();
        String missing = CancelRejects.missingId(requestId, origId);
        boolean replace = templateId == SbeRequestViews.ORDER_CANCEL_REPLACE_REQUEST;
        if (missing != null) {
            if (replace || templateId == SbeRequestViews.ORDER_CANCEL_REQUEST) {
                // no BusinessRejectRefID, as FIX's 35=j for this case has none
                store(encoder.businessReject(seqNo, templateId, CONDITIONALLY_REQUIRED_FIELD_MISSING, "",
                        missing + " is required; request rejected: " + reason, frame, 0));
            } else {
                LOG.error("Cannot send cancel reject without ClOrdID and OrigClOrdID session=FIXP {} reason={}",
                        current.compId(), reason);
            }
            return;
        }
        CancelRejects.fill(cancelReject, replace, cxlRejReason, order, requestId, origId, reason);
        store(encoder.cancelReject(cancelReject, frame, 0));
    }

    @Override
    public void rejectBusiness(final int businessRejectReason, final String refId, final String reason) {
        LOG.warn("Request refused session=FIXP {} seqNo={} businessRejectReason={} reason={}", current().compId(),
                seqNo, businessRejectReason, reason);
        store(encoder.businessReject(seqNo, templateId, businessRejectReason, refId, reason, frame, 0));
    }

    /// Refuses a request that lacks a field FIX 4.4 requires: a BusinessMessageReject, BusinessRejectReason
    /// 5 (conditionally required field missing), naming it, as FIX refuses the message before the
    /// translator sees it.
    ///
    /// @param field the field's name and tag
    void rejectRequired(final String field) {
        FixpSession current = current();
        LOG.warn("Request refused session=FIXP {} seqNo={}: {} is required", current.compId(), seqNo, field);
        store(encoder.businessReject(seqNo, templateId, CONDITIONALLY_REQUIRED_FIELD_MISSING, "",
                field + " is required", frame, 0));
    }

    private void store(final int length) {
        if (current().append(frame, 0, length, OrderEntrySink.NO_SHARD, OrderEntrySink.NO_POSITION)
                == FixpSession.NOT_APPENDED) {
            failed = true;
        }
    }

    private FixpSession current() {
        FixpSession s = session;
        if (s == null) {
            throw new IllegalStateException("FIXP: a reject with no request begun");
        }
        return s;
    }
}
