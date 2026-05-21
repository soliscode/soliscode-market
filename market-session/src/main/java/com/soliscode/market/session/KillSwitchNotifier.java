package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import quickfix.Session;
import quickfix.SessionID;
import quickfix.SessionNotFound;
import quickfix.field.Text;
import quickfix.field.TradSesStatus;
import quickfix.field.TradingSessionID;
import quickfix.fix44.TradingSessionStatus;

/// Constructs and sends FIX `TradingSessionStatus` (35=h) messages for kill switch events.
///
/// Called from `AdminCommandHandler` on the admin command listener thread.
public final class KillSwitchNotifier {

    private static final Logger log = LoggerFactory.getLogger(KillSwitchNotifier.class);

    // TradSesStatus values
    private static final int TRAD_SES_STATUS_HALTED  = 3;
    private static final int TRAD_SES_STATUS_RESUMED = 17;

    @SuppressWarnings("UnusedVariable") // QFJ session identity, used once notification dispatch lands
    private final @Nullable SessionID serverSessionId;

    /// Creates a notifier that sends from the given server session.
    ///
    /// @param serverSessionIdArg the QFJ session identity to send notifications from;
    ///     `null` defers until a session attaches
    public KillSwitchNotifier(final @Nullable SessionID serverSessionIdArg) {
        this.serverSessionId = serverSessionIdArg;
    }

    /// Sends a `TradingSessionStatus` notification for kill switch activation.
    ///
    /// @param fixSessionId the affected client session to notify
    /// @param scopeLabel human-readable scope description (e.g. "session FIRM1/COMP1")
    public void notifyKillSwitchActivated(final SessionID fixSessionId, final String scopeLabel) {
        String text = "Kill switch activated — order entry blocked for " + scopeLabel;
        send(fixSessionId, TRAD_SES_STATUS_HALTED, text);
    }

    /// Sends a `TradingSessionStatus` notification for kill switch release.
    ///
    /// @param fixSessionId the affected client session to notify
    /// @param scopeLabel human-readable scope description
    public void notifyKillSwitchReleased(final SessionID fixSessionId, final String scopeLabel) {
        String text = "Kill switch released — order entry resumed for " + scopeLabel;
        send(fixSessionId, TRAD_SES_STATUS_RESUMED, text);
    }

    // --- private helpers ---

    private void send(final SessionID targetSessionId, final int tradSesStatus, final String text) {
        TradingSessionStatus msg = new TradingSessionStatus(
                new TradingSessionID("SESSION"),
                new TradSesStatus(tradSesStatus));
        msg.set(new Text(text));
        try {
            Session.sendToTarget(msg, targetSessionId);
        } catch (SessionNotFound e) {
            log.warn("Could not send TradingSessionStatus to {} — session not connected: {}",
                    targetSessionId, text);
        }
    }
}
