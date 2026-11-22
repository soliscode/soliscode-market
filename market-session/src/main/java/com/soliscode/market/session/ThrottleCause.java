/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Why the message-rate throttle rejected a message, with the `Text` of its rejection (Feature 027
/// Rule RL-6).
public enum ThrottleCause {
    /// Over the limit under action `REJECT` (or `DROP`, for the disconnection reject).
    OVER_LIMIT("Rate limit exceeded: session message rate"),
    /// Over the limit under action `QUEUE`, and the queue is full.
    QUEUE_FULL("Rate limit exceeded: session message rate, queue full"),
    /// Over the limit under action `QUEUE`, and longer than a queue slot.
    TOO_LARGE("Rate limit exceeded: session message rate, message too large to queue"),
    /// Queued longer than the queue allows.
    EXPIRED("Rate limit exceeded: session message rate, queued message expired"),
    /// Still queued when the venue logs the session out.
    DISCARDED_AT_LOGOUT("Rate limit exceeded: session message rate, queued message discarded at logout");

    /// What is added to the `Text` of the message that triggers a disconnection (Rule RL-18).
    public static final String DISCONNECT_SUFFIX = "; session will be disconnected";

    /// The `Text` of the `Logout` that ends a session under Rule RL-18.
    public static final String LOGOUT_TEXT = "Message rate limit exceeded: session disconnected";

    private final String text;

    ThrottleCause(final String textArg) {
        this.text = textArg;
    }

    /// Returns the rejection's `Text`.
    ///
    /// @return the text
    public String text() {
        return text;
    }
}
