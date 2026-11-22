/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.session.artiogen.builder.TradingSessionStatusEncoder;

import uk.co.real_logic.artio.builder.Encoder;

/// Artio sibling of the QFJ {@code KillSwitchNotifier} — constructs `TradingSessionStatus`
/// (35=h) messages for kill-switch activation/release events without
/// depending on QuickFIX/J. Package-private new-class sibling per
/// `docs/tech-design/artio-migration/session-coexistence-shim.md` §3.1;
/// no production bean wiring during T-0133 (the QFJ
/// {@code KillSwitchNotifier} remains live until T-0129's acceptor flip).
///
/// **Output shape.** Returns a populated
/// {@link TradingSessionStatusEncoder} ready for the future
/// `ArtioSessionHandler` to serialise via the Artio
/// `Session#send` API (per ADR 032's encoder
/// model). The QFJ-side {@code KillSwitchNotifier#send} path that invokes
/// `Session.sendToTarget` directly is replaced in T-0129 by the
/// `ArtioMessageSender` interface defined here.
///
/// **Session identity.** Per `session-coexistence-shim.md` §5, sessions
/// are identified by the string projection
/// (`"FIX.4.4:SENDER->TARGET"`). The QFJ
/// `SessionID` parameter shrinks to a plain [String] for the
/// Artio sibling.
///
/// Thread safety: same as the QFJ {@code KillSwitchNotifier} — admin command-listener
/// thread.
public final class ArtioKillSwitchNotifier {

    private static final Logger LOG = LoggerFactory.getLogger(ArtioKillSwitchNotifier.class);

    /// FIX TradSesStatus values, matching the QFJ {@code KillSwitchNotifier}.
    private static final int TRAD_SES_STATUS_HALTED  = 3;
    private static final int TRAD_SES_STATUS_RESUMED = 17;

    /// Tag 336 — `TradingSessionID`. Kept as the constant `"SESSION"`
    /// for parity with the QFJ-side notifier.
    private static final String TRADING_SESSION_ID = "SESSION";

    // Artio session-key projection; consumed once notification dispatch lands in T-0129.
    @SuppressWarnings("UnusedVariable")
    private final @Nullable String serverSessionId;

    private final ArtioMessageSender sender;

    /// Creates a notifier that sends from the given server session.
    ///
    /// @param serverSessionIdArg the string-projection session id to
    ///     send notifications from; `null` defers until a session attaches
    /// @param senderArg          message sender (Artio session adapter)
    public ArtioKillSwitchNotifier(final @Nullable String serverSessionIdArg, final ArtioMessageSender senderArg) {
        this.serverSessionId = serverSessionIdArg;
        this.sender = senderArg;
    }

    /// Sends a `TradingSessionStatus` notification for kill-switch activation.
    ///
    /// @param fixSessionId the target session (string projection)
    /// @param scopeLabel   human-readable scope description
    void notifyKillSwitchActivated(final String fixSessionId, final String scopeLabel) {
        final String text = "Kill switch activated — order entry blocked for " + scopeLabel;
        send(fixSessionId, TRAD_SES_STATUS_HALTED, text);
    }

    /// Sends a `TradingSessionStatus` notification for kill-switch release.
    ///
    /// @param fixSessionId the target session (string projection)
    /// @param scopeLabel   human-readable scope description
    void notifyKillSwitchReleased(final String fixSessionId, final String scopeLabel) {
        final String text = "Kill switch released — order entry resumed for " + scopeLabel;
        send(fixSessionId, TRAD_SES_STATUS_RESUMED, text);
    }

    /// Builds a `TradingSessionStatus` encoder populated with the
    /// supplied fields. Public for test exercise; production code goes
    /// through [#notifyKillSwitchActivated] / [#notifyKillSwitchReleased].
    ///
    /// @param tradSesStatus FIX `TradSesStatus` (340) value
    /// @param text          FIX `Text` (58) value
    /// @return populated encoder ready for `Session.send`
    static TradingSessionStatusEncoder buildMessage(final int tradSesStatus, final String text) {
        TradingSessionStatusEncoder encoder = new TradingSessionStatusEncoder();
        encoder.tradingSessionID(TRADING_SESSION_ID);
        encoder.tradSesStatus(tradSesStatus);
        encoder.text(text);
        return encoder;
    }

    private void send(final String targetSessionId, final int tradSesStatus, final String text) {
        TradingSessionStatusEncoder encoder = buildMessage(tradSesStatus, text);
        if (!sender.send(encoder, targetSessionId)) {
            LOG.warn("Could not send TradingSessionStatus to {} — session not connected: {}",
                    targetSessionId, text);
        }
    }

    /// Artio message sender — the Artio sibling of QFJ's
    /// `Session::sendToTarget`. Production wires
    /// `uk.co.real_logic.artio.session.Session#send` via the future
    /// `ArtioMarketAcceptor` (T-0129); tests inject a capture stub.
    @FunctionalInterface
    public interface ArtioMessageSender {
        /// Sends a populated Artio encoder to the named session.
        ///
        /// @param encoder   populated Artio encoder
        /// @param sessionId target session (string projection)
        /// @return `true` on successful enqueue; `false` if the session
        ///     could not be resolved
        boolean send(Encoder encoder, String sessionId);
    }
}
