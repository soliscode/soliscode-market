/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.List;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.decoder.OrderMassStatusRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityDefinitionRequestDecoder;
import com.soliscode.market.session.artiogen.decoder.SecurityListRequestDecoder;
import com.soliscode.market.session.fixoe.MutableOeExecReportView;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// The order-entry acceptor's answers to requests for information: `OrderMassStatusRequest (35=AF)`,
/// `SecurityListRequest (35=x)` and `SecurityDefinitionRequest (35=c)`. Moved out of
/// [ArtioMarketAcceptor] unchanged (T-0376), which was at Checkstyle's limit on a file's length.
///
/// Single-threaded: the order-entry library's poller thread.
final class ArtioQueryRequests {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioQueryRequests.class);
    private static final long MSG_TYPE_SECURITY_LIST_REQ = 'x';

    private final OrderContextStore orderContextStore;
    private final ArtioExecutionReportBuilder execReportBuilder;
    private final OeOutboundSender oeSender;
    private final SecurityListRequestDecoder securityListRequestDecoder = new SecurityListRequestDecoder();
    private final SecurityDefinitionRequestDecoder securityDefinitionRequestDecoder =
            new SecurityDefinitionRequestDecoder();
    /// Reusable decoder for inbound `OrderMassStatusRequest (35=AF)`.
    private final OrderMassStatusRequestDecoder massStatusRequestDecoder = new OrderMassStatusRequestDecoder();
    /// Reusable view for the order-status reports of a mass status request.
    private final MutableOeExecReportView statusReportView = new MutableOeExecReportView();

    /// Creates the answers.
    ///
    /// @param orderContextStoreArg the open orders' contexts
    /// @param execReportBuilderArg fills the order-status reports
    /// @param oeSenderArg sends to the sessions, in their dialects
    ArtioQueryRequests(final OrderContextStore orderContextStoreArg,
            final ArtioExecutionReportBuilder execReportBuilderArg, final OeOutboundSender oeSenderArg) {
        this.orderContextStore = orderContextStoreArg;
        this.execReportBuilder = execReportBuilderArg;
        this.oeSender = oeSenderArg;
    }

    /// T-0129 slice 4c1 — Handles `OrderMassStatusRequest (35=AF)`.
    /// Streams an `ExecutionReport ExecType=I (OrderStatus)` per
    /// non-terminal order owned by this session. Honors the optional
    /// `Symbol (55)` filter. No 35=8 end-of-stream marker is emitted
    /// (FIX 4.4 §6.5b doesn't require one).
    void massStatus(final DirectBuffer buffer, final int offset, final int length, final int intSessionId,
            final Session session) {
        massStatusRequestDecoder.reset();
        massStatusRequestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
        final String massStatusReqId = massStatusRequestDecoder.massStatusReqIDAsString();
        // Instrument is optional on 35=AF. T-0182: asked its length when absent, the decoder throws.
        final @Nullable String symbolFilter = massStatusRequestDecoder.hasSymbol()
                ? massStatusRequestDecoder.symbolAsString() : null;

        orderContextStore.enumerateOpenOrders(intSessionId, session.compositeKey().remoteCompId(), ctx -> {
            if (symbolFilter != null && !symbolFilter.equals(ctx.symbol())) {
                return;
            }
            execReportBuilder.fillOrderStatus(ctx, massStatusReqId, statusReportView);
            // T-0152: all sends serialize through SessionOutboundWriter (inside the sender).
            final long pos = oeSender.sendExecutionReport(session, statusReportView);
            if (pos < 0L) {
                LOG.warn("Artio backpressure on MassStatus ER rc={} session={}", pos, session.compositeKey());
            }
        });
    }

    /// Feature 041: answers a `SecurityListRequest (35=x)` with a `SecurityList (35=y)`, or a
    /// `SecurityDefinitionRequest (35=c)` with a `SecurityDefinition (35=d)`. T-0343: a SecurityList
    /// may be several fragments, sent in order; a fragment not sent ends the answer. A request that
    /// cannot be answered is logged, not thrown to the library poller.
    void instrumentDiscovery(final @Nullable InstrumentDiscovery discovery, final long messageType,
            final DirectBuffer buffer, final int offset, final int length, final Session session) {
        if (discovery == null) {
            return;
        }
        try {
            List<? extends Encoder> answer;
            if (messageType == MSG_TYPE_SECURITY_LIST_REQ) {
                securityListRequestDecoder.reset();
                securityListRequestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
                answer = discovery.securityList(securityListRequestDecoder);
            } else {
                securityDefinitionRequestDecoder.reset();
                securityDefinitionRequestDecoder.decode(new MutableAsciiBuffer(buffer), offset, length);
                answer = List.of(discovery.securityDefinition(securityDefinitionRequestDecoder));
            }
            for (int i = 0; i < answer.size(); i++) {
                long pos = oeSender.sendEncoded(session, answer.get(i));
                if (pos < 0L) {
                    LOG.warn("Instrument discovery reply not sent rc={} session={} message={} of {}", pos,
                            session.compositeKey(), i + 1, answer.size());
                    return;
                }
            }
        } catch (final RuntimeException e) {
            LOG.warn("Instrument discovery request not answered: session={}", session.compositeKey(), e);
        }
    }
}
