/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// What the message-rate throttle does with a message over the limit (Feature 027 Rule RL-12).
public enum RateLimitAction {
    /// The message is rejected (Rule RL-6).
    REJECT,
    /// The message is discarded without reply (Rule RL-13).
    DROP,
    /// The message is held until the bucket has tokens for it (Rules RL-14 to RL-16).
    QUEUE
}
