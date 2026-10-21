package com.soliscode.market.session;

import java.util.function.BiConsumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.validation.AuthenticationStrategy;

/// Artio replacement for the former QFJ `ForceLogoutIoFilter`. T-0129 Slice 3 — runs
/// synchronously in the engine's poll thread during Logon decode and
/// authenticates inbound Logons against [PasswordAuthenticator].
/// Returns `true` to accept the session, `false` to reject (Artio then
/// emits the Logout reject + drops the TCP connection).
///
/// Per `docs/tech-design/artio-migration/session-coexistence-shim.md`
/// §6, this class replaces the MINA `IoFilter` machinery that QFJ
/// relied on; Artio has no `IoFilter` equivalent so the auth callback
/// lives on the engine's session-acquire path instead.
///
/// **Displacement-of-existing-session** is **out of scope of this
/// class**. QFJ's `ForceLogoutIoFilter` could synchronously inspect
/// QFJ's static `Session.lookupSession(sessionId)` map, disconnect
/// the old session, and mark it for displacement — Artio's
/// `AuthenticationStrategy.authenticate(...)` does not have a
/// session-registry view. The displacement handshake moves to the
/// containing `ArtioMarketAcceptor` (T-0129 Slice 3 / 4) which sees
/// pre-existing sessions via Artio's `SessionExistsHandler`
/// callback and can mark the displaced session there.
///
/// **Wired by**: `SessionConfiguration` in `market-app` (slice 4).
/// Until then, ships unwired alongside the QFJ-side filter.
///
/// Thread safety: stateless besides the injected `PasswordAuthenticator`,
/// which is thread-safe by contract.
public final class OrderEntryAuthenticationStrategy implements AuthenticationStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(OrderEntryAuthenticationStrategy.class);

    private final PasswordAuthenticator authenticator;
    /// T-0269: told of each Logon accepted, and whether it resets the sequence numbers.
    private volatile BiConsumer<String, Boolean> logonListener = (compId, reset) -> { };

    /// Creates a strategy backed by the given authenticator.
    ///
    /// @param authenticatorArg the password authenticator
    public OrderEntryAuthenticationStrategy(final PasswordAuthenticator authenticatorArg) {
        this.authenticator = authenticatorArg;
    }

    /// T-0269 (ADR 043): whether a Logon starts its session afresh: it resets the sequence numbers
    /// (`ResetSeqNumFlag=Y`) or starts them at 1. Sessions keep their numbers across logons with the
    /// session replication; a participant that starts again at 1 is taken to start afresh, as it
    /// was when sessions did not keep them.
    ///
    /// @param logon the Logon
    /// @return whether it starts afresh
    public static boolean freshLogon(final AbstractLogonDecoder logon) {
        return (logon.hasResetSeqNumFlag() && logon.resetSeqNumFlag()) || logon.header().msgSeqNum() == 1;
    }

    /// T-0269 (ADR 043): sets what is told of each Logon accepted (the participant's CompID, and
    /// whether the Logon starts the session afresh, [#freshLogon]), before the session reaches the
    /// library: a spare that took the session over then starts it afresh.
    ///
    /// @param listener the listener
    public void setLogonListener(final BiConsumer<String, Boolean> listener) {
        this.logonListener = listener;
    }

    /// Accepts the Logon iff [PasswordAuthenticator#authenticate]
    /// returns `true` for the FIX `Username` (tag 553) +
    /// `Password` (tag 554) carried on the Logon. The
    /// connecting client's CompID — which `PasswordAuthenticator`
    /// expects as the `senderCompId` arg — is read from
    /// `decoder.header().senderCompID()`.
    @Override
    public boolean authenticate(final AbstractLogonDecoder logon) {
        // Connecting client's CompID is on the Logon's sender side
        // (acceptor sees it as "from client" → `SenderCompID`).
        char[] senderChars = logon.header().senderCompID();
        int senderLen = logon.header().senderCompIDLength();
        String senderCompId = new String(senderChars, 0, senderLen);

        String password = logon.hasPassword()
                ? new String(logon.password(), 0, logon.passwordLength())
                : null;

        boolean ok = authenticator.authenticate(senderCompId, password);
        if (!ok) {
            LOG.warn("Rejecting Logon for {}: authentication failed", senderCompId);
        } else {
            logonListener.accept(senderCompId, freshLogon(logon));
        }
        return ok;
    }
}
