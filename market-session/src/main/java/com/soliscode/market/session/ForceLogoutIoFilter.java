package com.soliscode.market.session;

import java.io.IOException;

import org.apache.mina.core.filterchain.IoFilterAdapter;
import org.apache.mina.core.session.IoSession;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import quickfix.MessageUtils;
import quickfix.Session;
import quickfix.SessionID;
import quickfix.field.MsgType;

/// MINA filter that implements force-logout-old semantics for duplicate FIX logons.
///
/// Runs before QFJ's `AcceptorIoHandler` duplicate-connection check. When a Logon
/// message arrives for a CompID whose `Session` is already connected (has a Responder),
/// this filter authenticates the new logon and, on success, disconnects the old session
/// before allowing the new connection to proceed. The old session's resting orders are
/// preserved: `MarketAcceptor.markDisplacement` signals the `onLogout` path
/// to skip cancel-on-disconnect for the displaced session.
///
/// Industry convention (CME iLink, NYSE Pillar, NASDAQ OUCH): displacement preserves
/// the trader's resting book; COD fires only on genuine disconnects (graceful logout,
/// TCP FIN, heartbeat timeout).
///
/// If the new logon fails authentication, the new TCP connection is closed and the old
/// session is left untouched — preventing a hostile party who merely knows a CompID from
/// displacing an authenticated session.
public final class ForceLogoutIoFilter extends IoFilterAdapter {

    private static final Logger log = LoggerFactory.getLogger(ForceLogoutIoFilter.class);

    private static final String DISPLACEMENT_REASON = "Superseded by new logon from same CompID";

    private static final long RESPONDER_CLEAR_TIMEOUT_MS = 500L;

    private final PasswordAuthenticator authenticator;
    private final MarketAcceptor marketAcceptor;

    /// Creates a filter wired to the given authenticator and acceptor.
    ///
    /// @param authenticatorArg the password authenticator for validating displacement logons
    /// @param marketAcceptorArg the market acceptor for marking displaced sessions
    public ForceLogoutIoFilter(final PasswordAuthenticator authenticatorArg, final MarketAcceptor marketAcceptorArg) {
        this.authenticator = authenticatorArg;
        this.marketAcceptor = marketAcceptorArg;
    }

    @Override
    public void messageReceived(final NextFilter next, final IoSession ioSession, final Object message)
            throws Exception {
        if (message instanceof String fixMessage && isLogon(fixMessage)) {
            SessionID sessionId = safeReverseSessionID(fixMessage);
            if (sessionId != null) {
                Session existing = Session.lookupSession(sessionId);
                if (existing != null && existing.getResponder() != null) {
                    handleDuplicateLogon(fixMessage, existing, ioSession);
                    if (ioSession.isClosing()) {
                        return;
                    }
                }
            }
        }
        next.messageReceived(ioSession, message);
    }

    private void handleDuplicateLogon(final String fixMessage, final Session existing, final IoSession ioSession) {
        SessionID sessionId = existing.getSessionID();
        String compId = sessionId.getTargetCompID();
        String password = extractTag(fixMessage, 554);

        if (!authenticator.authenticate(compId, password)) {
            log.warn("Rejecting displacement attempt — authentication failed for {}", sessionId);
            ioSession.closeNow();
            return;
        }

        log.info("Displacing existing session {} due to new authenticated logon", sessionId);
        marketAcceptor.markDisplacement(sessionId);
        try {
            existing.disconnect(DISPLACEMENT_REASON, false);
        } catch (IOException e) {
            log.warn("IO error disconnecting displaced session {}: {}", sessionId, e.toString());
        }
        waitForResponderCleared(existing);
    }

    private static boolean isLogon(final String fixMessage) {
        try {
            return MsgType.LOGON.equals(MessageUtils.getMessageType(fixMessage));
        } catch (Throwable t) {
            return false;
        }
    }

    private static @Nullable SessionID safeReverseSessionID(final String fixMessage) {
        try {
            return MessageUtils.getReverseSessionID(fixMessage);
        } catch (Exception e) {
            return null;
        }
    }

    private static @Nullable String extractTag(final String fixMessage, final int tag) {
        String key = '\u0001' + Integer.toString(tag) + '=';
        int start = fixMessage.indexOf(key);
        if (start < 0) {
            String prefix = Integer.toString(tag) + '=';
            if (fixMessage.startsWith(prefix)) {
                int end = fixMessage.indexOf('\u0001', prefix.length());
                return end < 0 ? null : fixMessage.substring(prefix.length(), end);
            }
            return null;
        }
        int valueStart = start + key.length();
        int end = fixMessage.indexOf('\u0001', valueStart);
        return end < 0 ? null : fixMessage.substring(valueStart, end);
    }

    private static void waitForResponderCleared(final Session session) {
        long deadline = System.currentTimeMillis() + RESPONDER_CLEAR_TIMEOUT_MS;
        while (session.hasResponder() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
