/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Objects;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.fixoe.spi.OeCancelReplaceView;
import com.soliscode.market.api.fixoe.spi.OeCancelView;
import com.soliscode.market.api.fixoe.spi.OeFixFormatPlugin;
import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelView;
import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.api.fixoe.spi.OeRequestSink;
import com.soliscode.market.session.fixoe.OeSessionDialects;

/// A FIX mass cancel that the throttle rejects, as its session's dialect reads it (T-0487, Feature 040
/// §6.3). A request that is not throttled is read the same way, so both have one result. The
/// acceptor's scan is not used, except for its ClOrdID, as [#reject] says: it can stop at a malformed
/// field, and lose the ClOrdID or the type.
///
/// @param clOrdId its ClOrdID, empty when it has none
/// @param type its type
/// @param problem what the dialect finds wrong, or `null`
record ThrottledMassCancel(String clOrdId, OeMassCancelRequestType type, @Nullable OeRequestProblem problem) {

    private static final Logger LOG = LoggerFactory.getLogger(ThrottledMassCancel.class);

    private static final int BUSINESS_REJECT_APPLICATION_NOT_AVAILABLE = 4;

    /// Rejects one: with a report (35=r), or with a business reject (35=j) when it cannot be decoded, or
    /// its type is missing, too long or repeated, since no report can be written for it.
    ///
    /// @param dialect the session's dialect, or `null` when it has none
    /// @param request the request
    /// @param scannedClOrdId the ClOrdID of the acceptor's scan, used when the dialect's view gives none
    /// @param core sends the report
    /// @param origin the session it came on
    /// @param rejects where a business reject goes
    /// @param text the throttle's text
    static void reject(final OeSessionDialects.@Nullable Dialect dialect, final QueuedRequest request,
            final @Nullable String scannedClOrdId, final OrderEntryCore core, final OrderEntryOrigin origin,
            final RejectSink rejects, final String text) {
        Reader reader = new Reader();
        ThrottledMassCancel read = dialect != null && decode(dialect.plugin(), request, reader) ? reader.read : null;
        if (read != null && read.canBeReported()) {
            core.rejectThrottled(request.messageType(), read.clOrdId, null, read.type.value(), origin, rejects, text);
            return;
        }
        String known = reader.clOrdId; // given by the view, whatever then failed
        rejects.rejectBusiness(BUSINESS_REJECT_APPLICATION_NOT_AVAILABLE,
                known != null ? known : MassCancelRequestDescriptor.answerClOrdId(scannedClOrdId), text);
    }

    private boolean canBeReported() {
        return type.state() == OeMassCancelRequestType.State.VALID
                && (problem == null || !RequestProblems.noReport(problem));
    }

    /// Has the dialect decode a request, and returns whether it could.
    private static boolean decode(final OeFixFormatPlugin dialect, final QueuedRequest request, final Reader reader) {
        byte[] message = new byte[request.length()];
        request.buffer().getBytes(request.offset(), message);
        try {
            return dialect.decodeApplicationMessage(request.messageType(), message, 0, message.length, reader);
        } catch (final RuntimeException e) {
            LOG.error("Failed to decode a throttled OrderMassCancelRequest", e);
            return false;
        }
    }

    /// Keeps what a mass cancel's view says, all read while it is decoded. Its ClOrdID is kept apart, so
    /// that it is still known when the view or the decoding then fails, also when the plugins' proxy
    /// catches the failure.
    private static final class Reader implements OeRequestSink {
        private @Nullable ThrottledMassCancel read;
        private @Nullable String clOrdId;

        @Override
        public void onMassCancel(final OeMassCancelView view) {
            read = null;
            clOrdId = null;
            // a plugin may give none of either: thrown here, it is caught as any other failure of its view
            String id = MassCancelRequestDescriptor.answerClOrdId(Objects.requireNonNull(view.clOrdId(), "clOrdId"));
            clOrdId = id;
            OeMassCancelRequestType type = Objects.requireNonNull(view.massCancelRequestType(),
                    "massCancelRequestType");
            read = new ThrottledMassCancel(id, type, view.problem());
        }

        @Override
        public void onNewOrder(final OeNewOrderView view) {
            // not a mass cancel
        }

        @Override
        public void onCancel(final OeCancelView view) {
            // not a mass cancel
        }

        @Override
        public void onCancelReplace(final OeCancelReplaceView view) {
            // not a mass cancel
        }
    }
}
