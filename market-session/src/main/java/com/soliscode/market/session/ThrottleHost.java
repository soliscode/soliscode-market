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
