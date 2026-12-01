/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.BiConsumer;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import uk.co.real_logic.artio.decoder.AbstractLogonDecoder;
import uk.co.real_logic.artio.decoder.SessionHeaderDecoder;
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
/// Thread safety: stateless besides the injected `PasswordAuthenticator` and
/// [AuthFailureThrottler], which are thread-safe, and the [SequenceResets], which are synchronized.
public final class OrderEntryAuthenticationStrategy implements AuthenticationStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(OrderEntryAuthenticationStrategy.class);

    private final PasswordAuthenticator authenticator;
    /// T-0280: locks a SenderCompID out after repeated failures (`market.sessions.max-auth-failures`).
    private final AuthFailureThrottler throttler;
    /// T-0269: told of each Logon accepted, and whether it resets the sequence numbers.
    private volatile BiConsumer<String, Boolean> logonListener = (compId, reset) -> { };
    /// T-0237: the daily sequence resets ([#startsAfresh]).
    private volatile SequenceResets resets = new SequenceResets();
    /// T-0439: the CompIDs configured for another protocol (Feature 042 Rule SET-1).
    private volatile Predicate<String> otherProtocol = compId -> false;

    /// Creates a strategy backed by the given authenticator and lockout.
    ///
    /// @param authenticatorArg the password authenticator
    /// @param throttlerArg     the auth-failure lockout
    public OrderEntryAuthenticationStrategy(final PasswordAuthenticator authenticatorArg,
            final AuthFailureThrottler throttlerArg) {
        this.authenticator = authenticatorArg;
        this.throttler = throttlerArg;
    }

    /// T-0439 (Feature 042 Rule SET-1): sets which CompIDs are configured for another protocol (FIXP),
    /// whose Logons the FIX port refuses before their password is checked and without counting a
    /// failure, as the binary port refuses a FIX session's Negotiate.
    ///
    /// @param otherProtocolArg whether a CompID is configured for another protocol
    public void setOtherProtocol(final Predicate<String> otherProtocolArg) {
        this.otherProtocol = otherProtocolArg;
    }

    /// T-0237: sets the daily sequence resets, which decide whether a Logon at 1 continues the
    /// session ([#startsAfresh]).
    ///
    /// @param resetsArg the resets
    public void setSequenceResets(final SequenceResets resetsArg) {
        this.resets = resetsArg;
    }

    /// T-0237 (the exchange model; T-0269, ADR 043): whether a Logon starts its session afresh.
    /// Sessions keep their numbers across logons within a trading day, and the reports made while a
    /// participant was logged off are fetched by its resend request. A Logon starts afresh, and gives
    /// those up, when it resets the sequence numbers (`ResetSeqNumFlag=Y`), or starts them at 1,
    /// unless the venue reset the participant's numbers at the end of the day while it was logged off
    /// and this is its first Logon since ([SequenceResets]): then 1 is the number the session
    /// expects.
    ///
    /// @param logon the Logon
    /// @return whether it starts afresh
    public boolean startsAfresh(final AbstractLogonDecoder logon) {
        if (logon.hasResetSeqNumFlag() && logon.resetSeqNumFlag()) {
            return true;
        }
        SessionHeaderDecoder header = logon.header();
        return header.msgSeqNum() == 1 && !resets.awaitingFirstLogon(senderCompId(logon),
                new String(header.beginString(), 0, header.beginStringLength()));
    }

    /// T-0269 (ADR 043): sets what is told of each Logon accepted (the participant's CompID, and
    /// whether the Logon starts the session afresh, [#startsAfresh]), before the session reaches the
    /// library: a spare that took the session over then starts it afresh.
    ///
    /// @param listener the listener
    public void setLogonListener(final BiConsumer<String, Boolean> listener) {
        this.logonListener = listener;
    }

    /// Accepts the Logon iff the SenderCompID is not locked out and
    /// [PasswordAuthenticator#authenticate] returns `true` for the FIX
    /// `Password` (tag 554) carried on the Logon. The
    /// connecting client's CompID — which `PasswordAuthenticator`
    /// expects as the `senderCompId` arg — is read from
    /// `decoder.header().senderCompID()`.
    ///
    /// T-0280: a failure is counted by the [AuthFailureThrottler], and a success clears the count.
    /// A locked-out SenderCompID is refused without its password being checked.
    @Override
    public boolean authenticate(final AbstractLogonDecoder logon) {
        if (!checkCredentials(logon)) {
            return false;
        }
        logonAccepted(logon);
        return true;
    }

    /// T-0181: the credential checks of [#authenticate], without telling the Logon listener: the
    /// order-entry engine's strategy checks the session's dialect between the two
    /// ([#logonAccepted]). A failure is counted, and a success clears the count, as in [#authenticate].
    ///
    /// @param logon the Logon
    /// @return whether its CompID and password are accepted
    public boolean checkCredentials(final AbstractLogonDecoder logon) {
        // Connecting client's CompID is on the Logon's sender side
        // (acceptor sees it as "from client" → `SenderCompID`).
        String senderCompId = senderCompId(logon);
        if (otherProtocol.test(senderCompId)) {
            LOG.warn("Rejecting Logon for {}: the session is configured for FIXP, on the binary order-entry port",
                    senderCompId);
            return false;
        }
        if (throttler.isLockedOut(senderCompId)) {
            LOG.warn("Rejecting Logon for {}: locked out after repeated authentication failures", senderCompId);
            return false;
        }

        String password = logon.hasPassword()
                ? new String(logon.password(), 0, logon.passwordLength())
                : null;

        boolean ok = authenticator.authenticate(senderCompId, password);
        if (!ok) {
            throttler.recordFailure(senderCompId);
            LOG.warn("Rejecting Logon for {}: authentication failed", senderCompId);
        } else {
            throttler.recordSuccess(senderCompId);
        }
        return ok;
    }

    /// T-0181: tells the Logon listener (T-0269) of a Logon that is accepted, which [#authenticate]
    /// does after [#checkCredentials].
    ///
    /// @param logon the accepted Logon
    public void logonAccepted(final AbstractLogonDecoder logon) {
        logonListener.accept(senderCompId(logon), startsAfresh(logon));
    }

    private static String senderCompId(final AbstractLogonDecoder logon) {
        return new String(logon.header().senderCompID(), 0, logon.header().senderCompIDLength());
    }
}
