/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Rate-limit states for tests (T-0375): the throttle on, a bucket of a given capacity that does
/// not refill, holding a given number of tokens.
final class RateLimitTestContexts {

    private RateLimitTestContexts() {
    }

    /// A session's state whose bucket holds `tokens` of `capacity`, never refilled.
    ///
    /// @param capacity the capacity
    /// @param tokens the tokens it holds
    /// @return the state
    static SessionRateLimitContext withTokens(final double capacity, final double tokens) {
        RateLimitSettings venue = RateLimitSettings.withDefaults(true);
        venue.setSessionCapacity(capacity);
        venue.setSessionRefillPerSecond(0);
        SessionRateLimitContext ctx = new SessionRateLimitContext("S", SessionThrottleSettings.ofVenue(venue), null);
        ctx.tokenBucket().tryConsume(capacity - tokens);
        return ctx;
    }
}
