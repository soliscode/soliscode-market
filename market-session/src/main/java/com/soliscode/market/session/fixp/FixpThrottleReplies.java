package com.soliscode.market.session.fixp;

/// The replies the message-rate throttle sends on a FIXP session (Feature 042 Rule THR-2), each
/// referring to the message's FIXP number.
///
/// Until T-0433 the acceptor's replies are [UnsupportedMessageReject]'s: a BusinessMessageReject
/// with the throttle's text for every message. T-0433 sends the reject the message's FIX
/// counterpart gets (an ExecutionReport rejected for a new order, an OrderCancelReject for a cancel
/// or a replace, an OrderMassCancelReport rejected for a mass cancel).
///
/// Thread safety: called on the acceptor's thread, which runs the throttle.
public interface FixpThrottleReplies {

    /// Rejects a message the throttle stopped (Rule RL-6), at its arrival or from its queue. A
    /// reject that is not stored (the store failed, which ends the connection) leaves the message
    /// not accepted, so that its resend is taken (design §3.3, §9).
    ///
    /// @param session the configured session
    /// @param seqNo the message's FIXP number
    /// @param templateId its template id
    /// @param text the throttle's text
    /// @return whether the reject was stored
    boolean reject(FixpSession session, long seqNo, int templateId, String text);

    /// The throttle's rate-limit warning (Rule RL-8). The binary schema has no message for it yet
    /// (FIX sends a TradingSessionStatus), so it is logged until T-0445 carries it over SBE.
    ///
    /// @param session the configured session
    /// @param text the warning's text
    void warn(FixpSession session, String text);
}
