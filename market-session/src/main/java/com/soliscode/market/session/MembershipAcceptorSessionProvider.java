package com.soliscode.market.session;

import java.util.Optional;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Session;

import quickfix.SessionID;
import quickfix.mina.SessionConnector;
import quickfix.mina.acceptor.AcceptorSessionProvider;

/// QuickFIX/J `AcceptorSessionProvider` that gates on
/// `MembershipService.findSession(targetCompId)`. Feature 031 Phase 4.2.
///
/// Wired into the `AbstractSocketAcceptor` via `setSessionProvider(addr, ...)`
/// after the acceptor has started. QFJ calls `getSession(sessionID, connector)`
/// when a Logon arrives for a `SessionID` not in the static registry — so
/// this provider only sees previously-unknown sessions.
///
/// Behavior:
/// - If the membership service has a non-removed `Session` for the target
///   CompID, delegate to a `DynamicAcceptorSessionProvider` that builds a
///   session on the fly from a template settings entry.
/// - Otherwise return null, which causes QFJ to reject the logon.
///
/// Statically-configured sessions (YAML firms at startup) bypass this
/// provider entirely — QFJ returns them directly from its pre-registered
/// session map. This provider is for runtime-added sessions.
public final class MembershipAcceptorSessionProvider implements AcceptorSessionProvider {

    private static final Logger log = LoggerFactory.getLogger(
            MembershipAcceptorSessionProvider.class);

    private final MembershipService membershipService;
    private final AcceptorSessionProvider dynamicDelegate;

    /// Creates the provider.
    ///
    /// @param membershipServiceArg the firm/account/session entity registry
    /// @param dynamicDelegateArg   a QFJ `DynamicAcceptorSessionProvider` that
    ///                          builds sessions from a wildcard template
    public MembershipAcceptorSessionProvider(final @Nullable MembershipService membershipServiceArg,
                                             final @Nullable AcceptorSessionProvider dynamicDelegateArg) {
        if (membershipServiceArg == null) {
            throw new IllegalArgumentException("membershipService is required");
        }
        if (dynamicDelegateArg == null) {
            throw new IllegalArgumentException("dynamicDelegate is required");
        }
        this.membershipService = membershipServiceArg;
        this.dynamicDelegate = dynamicDelegateArg;
    }

    @Override
    public quickfix.@Nullable Session getSession(final SessionID sessionID, final SessionConnector connector) {
        // QFJ's acceptor-side CompID convention:
        //   sessionID.getSenderCompID() = acceptor's own CompID (e.g. "MARKET")
        //   sessionID.getTargetCompID() = client's CompID (e.g. "CLIENT1")
        // `MembershipService.findSession(sender, target)` keys by the pair
        // so a mismatched sender yields Optional.empty() — no need for a
        // separate sender-check after the lookup.
        String senderCompId = sessionID.getSenderCompID();
        String targetCompId = sessionID.getTargetCompID();
        Optional<Session> membership = membershipService.findSession(
                senderCompId, targetCompId);
        if (membership.isEmpty()) {
            log.warn("dynamic-session.reject unknown sender={} target={}",
                    senderCompId, targetCompId);
            return null;
        }
        Session session = membership.get();
        if (session.removed()) {
            log.warn("dynamic-session.reject removed sender={} target={}",
                    senderCompId, targetCompId);
            return null;
        }
        log.info("dynamic-session.accept sender={} target={} firmId={}",
                senderCompId, targetCompId, session.firmId());
        return dynamicDelegate.getSession(sessionID, connector);
    }
}
