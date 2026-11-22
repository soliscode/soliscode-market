/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeCodes;
import com.soliscode.market.session.artiogen.builder.QuoteRequestRejectEncoder;
import com.soliscode.market.session.fixoe.MutableOeRejectView;

import uk.co.real_logic.artio.session.Session;

/// The refusals of one inbound message on an order-entry session ([ArtioMarketAcceptor]): an
/// `ExecutionReport` reject, an `OrderCancelReject`, a `QuoteRequestReject`, a `QuoteStatusReport`
/// or a `BusinessMessageReject`, each echoing the identifiers [InboundOrderContext] snapshotted from
/// the message. Moved out of the acceptor unchanged (T-0425); it logs under the acceptor's logger.
final class SessionRejectionCallback implements ArtioFixTranslator.RejectionCallback {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioMarketAcceptor.class);

    private final OeRejectSender rejects;
    private final OeOutboundSender oeSender;
    private final InboundOrderContext inboundContext;
    private final String compositeKey;
    private final Session session;
    private final long messageType;

    /// Creates the callback for one message.
    ///
    /// @param rejectsArg the acceptor's reject sender
    /// @param oeSenderArg the order-entry dialect's sender
    /// @param inboundContextArg the identifiers snapshotted from the message
    /// @param compositeKeyArg the session's composite key, for logs
    /// @param sessionArg the session the message came on
    /// @param messageTypeArg the message's packed `MsgType`
    SessionRejectionCallback(final OeRejectSender rejectsArg, final OeOutboundSender oeSenderArg,
            final InboundOrderContext inboundContextArg, final String compositeKeyArg, final Session sessionArg,
            final long messageTypeArg) {
        this.rejects = rejectsArg;
        this.oeSender = oeSenderArg;
        this.inboundContext = inboundContextArg;
        this.compositeKey = compositeKeyArg;
        this.session = sessionArg;
        this.messageType = messageTypeArg;
    }

    @Override
    public void rejectOrder(final long orderId, final String reason) {
        LOG.warn("Order rejected session={} orderId={} reason={}",
                compositeKey, orderId, reason);
        rejects.sendOrderReject(session, orderId, 0, reason, inboundContext);
    }

    @Override
    public void rejectOrderWithReason(final long orderId, final int ordRejReason,
                                       final String reason) {
        LOG.warn("Order rejected session={} orderId={} ordRejReason={} reason={}",
                compositeKey, orderId, ordRejReason, reason);
        rejects.sendOrderReject(session, orderId, ordRejReason, reason, inboundContext);
    }

    @Override
    public void rejectQuote(final String quoteReqId, final @Nullable String quoteId, final int quoteStatus,
                            final String reason) {
        LOG.warn("Quote rejected session={} quoteReqId={} quoteId={} status={} reason={}",
                compositeKey, quoteReqId, quoteId, quoteStatus, reason);
        rejects.sendQuoteReject(session, quoteReqId, quoteId, inboundContext.symbol, quoteStatus, reason);
    }

    @Override
    public void rejectQuoteRequest(final String quoteReqId, final String symbol, final int reason,
                                   final String text) {
        LOG.warn("QuoteRequest refused session={} quoteReqId={} reason={} text={}",
                compositeKey, quoteReqId, reason, text);
        QuoteRequestRejectEncoder enc = new QuoteRequestRejectEncoder();
        enc.quoteReqID(quoteReqId);
        enc.quoteRequestRejectReason(reason);
        // NoRelatedSym, with the Instrument, is required on a FIX 4.4 QuoteRequestReject.
        enc.relatedSymGroup(1).instrument().symbol(symbol.isEmpty() ? RfqIds.NO_SYMBOL : symbol);
        enc.text(text);
        final long pos = SessionOutboundWriter.send(session, enc);
        if (pos < 0L) {
            LOG.warn("Backpressure sending QuoteRequestReject rc={} session={}", pos, session.compositeKey());
        }
    }

    @Override
    public void rejectQuoteList(final String quoteReqId, final java.util.List<String> symbols,
                                final int reason, final String text) {
        LOG.warn("RFQ list refused session={} quoteReqId={} lines={} reason={} text={}",
                compositeKey, quoteReqId, symbols.size(), reason, text);
        final long pos = SessionOutboundWriter.send(session,
                ArtioRfqListTranslator.listReject(quoteReqId, symbols, reason, text));
        if (pos < 0L) {
            LOG.warn("Backpressure sending QuoteRequestReject rc={} session={}", pos, session.compositeKey());
        }
    }

    @Override
    public void rejectQuoteStatusRequest(final String quoteStatusReqId, final @Nullable String quoteId,
                                         final int quoteStatus, final String reason) {
        final long pos = SessionOutboundWriter.send(session, RfqStatusRefusals.statusRefused(
                quoteStatusReqId, quoteId, inboundContext.symbol, quoteStatus, reason));
        if (pos < 0L) {
            LOG.warn("Backpressure sending QuoteStatusReport rc={} session={}", pos, session.compositeKey());
        }
    }

    @Override
    public void rejectBusiness(final int businessRejectReason, final String refId, final String reason) {
        LOG.warn("RFQ message refused session={} msgType={} reason={} refId={} text={}",
                compositeKey, ArtioMarketAcceptor.msgTypeToString(messageType), businessRejectReason, refId,
                reason);
        MutableOeRejectView reject = new MutableOeRejectView();
        reject.set(ArtioMarketAcceptor.msgTypeToString(messageType), businessRejectReason, refId, reason);
        final long pos = oeSender.sendBusinessReject(session, reject);
        if (pos < 0L) {
            LOG.warn("Backpressure sending BusinessMessageReject rc={} session={}",
                    pos, session.compositeKey());
        }
    }

    @Override
    public void rejectCancel(final String reason) {
        rejectCancel(OeCodes.CXL_REJ_OTHER, null, reason);
    }

    @Override
    public void rejectCancel(final int cxlRejReason, final @Nullable MutableOrderContext order,
                             final String reason) {
        LOG.warn("Cancel rejected session={} cxlRejReason={} reason={}",
                compositeKey, cxlRejReason, reason);
        rejects.sendCancelReject(session, messageType, cxlRejReason, order, reason, inboundContext);
    }
}
