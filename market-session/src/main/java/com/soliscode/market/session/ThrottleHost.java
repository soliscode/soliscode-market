/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// What the message-rate throttle (Feature 027) needs of one session's protocol: it processes a
/// message released from the session's queue and sends the throttle's replies, each in the
/// protocol the session speaks (Feature 042 Rule THR-2). One per registered session; called on the
/// session layer's poller thread.
public interface ThrottleHost {

    /// T-0376 (Rule TX-6): `BusinessRejectReason (380)` 8, throttle limit exceeded.
    int REJECT_THROTTLE_LIMIT_EXCEEDED = 8;
    /// T-0376 (Rule TX-6): `BusinessRejectReason (380)` 9, throttle limit exceeded, session will be
    /// disconnected.
    int REJECT_THROTTLE_DISCONNECT = 9;
    /// T-0376 (Rule TX-6): `BusinessRejectReason (380)` 10, throttled messages rejected on request.
    int REJECT_THROTTLED_ON_REQUEST = 10;

    /// Processes a message released from the queue as if it had just arrived, past the gate: it is
    /// translated and checked from the start (Rule RL-16).
    ///
    /// @param request the message
    void process(QueuedRequest request);

    /// T-0469: whether what the throttle releases or expires for the session may be answered now. The
    /// poller sends the answers itself and cannot wait: while the engine may hold the session (the
    /// order-entry library stalled, [LibraryTakeoverGate]) its queue is kept, and drained once the
    /// session is the library's again.
    ///
    /// @return whether to drain the session's queue now
    default boolean sendable() {
        return true;
    }

    /// Sends the throttle's rejection of a message, for its type (Rule RL-6).
    ///
    /// @param request the message
    /// @param text the rejection's text
    void reject(QueuedRequest request, String text);

    /// T-0376: sends the throttle's rejection of a message, with the `BusinessRejectReason (380)` that
    /// a session with the throttle extension answers it with (Rule TX-6). A session without it
    /// answers as [#reject(QueuedRequest, String)] does.
    ///
    /// @param request the message
    /// @param text the rejection's text
    /// @param extensionReason [#REJECT_THROTTLE_LIMIT_EXCEEDED], [#REJECT_THROTTLE_DISCONNECT] or
    ///        [#REJECT_THROTTLED_ON_REQUEST]
    default void reject(final QueuedRequest request, final String text, final int extensionReason) {
        reject(request, text);
    }

    /// T-0376 (Rule TX-4): the limits announced to a session with the throttle extension have changed
    /// at runtime: it is told the new ones. Nothing for a session without it.
    default void limitsChanged() {
    }

    /// Logs a dropped message (Rule RL-13).
    ///
    /// @param request the message
    void dropped(QueuedRequest request);

    /// Sends the rate-limit warning (Rule RL-8).
    ///
    /// @param text the warning's text
    void warn(String text);

    /// Ends the session: the venue's logout, then the disconnection.
    ///
    /// @param text the logout's text
    /// @return a non-negative position once it is sent; negative if it was not
    long logout(String text);
}
