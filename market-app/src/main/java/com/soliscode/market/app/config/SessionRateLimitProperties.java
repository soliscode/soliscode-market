/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.RateLimitAction;
import com.soliscode.market.session.SessionRateLimitOverride;

/// A session's overrides of the throttle's venue defaults, `rate-limit` in a session's entry
/// (Feature 027 Rule RL-3). A field left out uses the venue default. The weights cannot be
/// overridden per session.
///
/// @param enabled the master switch for the session
/// @param capacity bucket capacity
/// @param refillPerSecond refill rate per second
/// @param action what happens to an over-limit message
/// @param queue the queue's bounds
/// @param disconnect disconnection on sustained breach
/// @param warningThresholdPct the warning threshold, percent
/// @param extension the FIX 5.0 SP2 throttle extension
public record SessionRateLimitProperties(
        @Nullable Boolean enabled,
        @Nullable Integer capacity,
        @Nullable Integer refillPerSecond,
        @Nullable RateLimitAction action,
        RateLimitProperties.@Nullable Queue queue,
        RateLimitProperties.@Nullable Disconnect disconnect,
        @Nullable Double warningThresholdPct,
        RateLimitProperties.@Nullable Extension extension
) {
    /// Returns the override's boot values.
    ///
    /// @return the values, `null` where a field inherits
    public SessionRateLimitOverride.Values values() {
        RateLimitProperties.Queue q = queue;
        RateLimitProperties.Disconnect d = disconnect;
        RateLimitProperties.Extension e = extension;
        Integer maxWait = q != null ? q.maxWaitMillis() : null;
        return new SessionRateLimitOverride.Values(enabled, capacity, refillPerSecond, action,
                q != null ? q.maxMessages() : null, maxWait != null ? Long.valueOf(maxWait) : null,
                d != null ? d.enabled() : null, d != null ? d.maxThrottled() : null,
                d != null ? d.windowSeconds() : null, warningThresholdPct,
                e != null ? e.enabled() : null, e != null ? e.notifyOnLogon() : null);
    }
}
