/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Set;
import java.util.function.BooleanSupplier;

import org.agrona.DirectBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.BusinessMessageRejectEncoder;
import com.soliscode.market.session.artiogen.decoder.TradeCaptureReportRequestDecoder;

import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionAcquiredInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.session.Session;

/// T-0606 (ADR 064, section 2): the drop-copy role's sessions. A session is taken only if it is configured for drop
/// copy and its firm is one of this partition's (firm 0 never is); any other is logged out. A
/// TradeCaptureReportRequest goes to [DropCopyService]; every other application message is refused with a
/// BusinessMessageReject, as on a gateway's drop-copy port (DC-2).
///
/// Thread safety: the drop-copy library's poller thread.
public final class DropCopySessionHandler implements SessionAcquireHandler, SessionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(DropCopySessionHandler.class);
    /// BusinessRejectReason 3: unsupported message type.
    private static final int UNSUPPORTED_MESSAGE_TYPE = 3;

    private final SessionRegistry registry;
    private final Set<Integer> firms;
    private final DropCopyService service;
    private final BooleanSupplier ready;

    /// Creates the handler.
    ///
    /// @param registryArg the configured sessions
    /// @param firmsArg this partition's firms
    /// @param serviceArg drop copy
    /// @param readyArg whether the reports are caught up with every shard: until then a Logon is logged out (DC-10)
    public DropCopySessionHandler(final SessionRegistry registryArg, final Set<Integer> firmsArg,
            final DropCopyService serviceArg, final BooleanSupplier readyArg) {
        this.registry = registryArg;
        this.firms = Set.copyOf(firmsArg);
        this.service = serviceArg;
        this.ready = readyArg;
    }

    /// The key a session is known by.
    ///
    /// @param session the session
    /// @return its key
    static String key(final Session session) {
        return session.compositeKey().localCompId() + "->" + session.compositeKey().remoteCompId();
    }

    @Override
    public SessionHandler onSessionAcquired(final Session session, final SessionAcquiredInfo info) {
        String local = session.compositeKey().localCompId();
        String remote = session.compositeKey().remoteCompId();
        SessionRegistry.SessionInfo configured = registry.get(local, remote);
        if (configured == null || configured.sessionType() != SessionRegistry.SessionType.DROP_COPY) {
            LOG.warn("Drop copy: session {} is not configured for drop copy; logged out", key(session));
            SessionOutboundWriter.logoutAndDisconnect(session, "Not a drop-copy session");
            return this;
        }
        if (!ready.getAsBoolean()) {
            LOG.info("Drop copy: session {} logged out: still reading every shard's output", key(session));
            SessionOutboundWriter.logoutAndDisconnect(session, "Drop copy is starting; log on again shortly");
            return this;
        }
        int firmId = configured.firmId();
        if (firmId == 0 || !firms.contains(firmId)) {
            LOG.warn("Drop copy: session {} of firm {} is not this partition's (firms {}); logged out", key(session),
                    firmId, firms);
            SessionOutboundWriter.logoutAndDisconnect(session,
                    firmId == 0 ? "A drop-copy session must have a firm" : "Firm not served here");
            return this;
        }
        service.logon(key(session), session, firmId);
        return this;
    }

    @Override
    public Action onMessage(final DirectBuffer buffer, final int offset, final int length, final int libraryId,
            final Session session, final int sequenceIndex, final long messageType, final long timestampInNs,
            final long position, final OnMessageInfo messageInfo) {
        if (messageType == TradeCaptureReportRequestDecoder.MESSAGE_TYPE) {
            service.onRequest(key(session), buffer, offset, length);
            return Action.CONTINUE;
        }
        BusinessMessageRejectEncoder reject = new BusinessMessageRejectEncoder();
        reject.refMsgType(ArtioMarketAcceptor.msgTypeToString(messageType))
                .businessRejectReason(UNSUPPORTED_MESSAGE_TYPE)
                .text("Only TradeCaptureReportRequest is accepted on a drop-copy session");
        // Codex's review: a reject refused for back-pressure is not lost: the message is given again, and answered
        // then.
        long sent = SessionOutboundWriter.sendOnce(session, reject);
        return sent < 0 && SessionOutboundWriter.retryable(sent) ? Action.ABORT : Action.CONTINUE;
    }

    @Override
    public void onTimeout(final int libraryId, final Session session) {
        // Artio's own heartbeats and test requests handle a quiet client.
    }

    @Override
    public void onSlowStatus(final int libraryId, final Session session, final boolean slow) {
        // A slow client falls behind in drop copy's window, and is told if it falls out of it.
    }

    @Override
    public Action onDisconnect(final int libraryId, final Session session, final DisconnectReason reason) {
        service.logoff(key(session), session);
        LOG.info("Drop copy: session {} gone ({})", key(session), reason);
        return Action.CONTINUE;
    }

    @Override
    public void onSessionStart(final Session session) {
        // Taken in onSessionAcquired.
    }
}
