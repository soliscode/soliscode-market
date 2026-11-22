/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.market.api.AdminCommand;

/// Per-connection token-bucket rate limiter.
///
/// Limits state-mutating commands (types 1-13) to `commandRateLimit` per second
/// per connection. Kill switch commands (types 7–9) and read-only queries (types 14+)
/// are exempt from rate limiting. Returns `RATE_LIMITED` (status 8 → HTTP 429)
/// when exceeded (Rule AD-17).
///
/// Thread safety: per-connection state is maintained in a ConcurrentHashMap;
/// token bucket state per connection is updated with atomic operations.
public class AdminCommandRateLimiter {

    private final int commandRateLimit;  // commands per second
    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();

    /// Creates a rate limiter with the given per-second command limit.
    ///
    /// @param commandRateLimitArg maximum state-mutating commands per second per connection
    public AdminCommandRateLimiter(final int commandRateLimitArg) {
        this.commandRateLimit = commandRateLimitArg;
    }

    /// Returns true if the command is allowed for the given connection.
    /// Returns false if the rate limit is exceeded (caller should return RATE_LIMITED).
    ///
    /// @param connectionId identifies the connection (CompID for FIX, IP:port for REST)
    /// @param command the command to check
    /// @return true if the command is within the rate limit
    public boolean isAllowed(final String connectionId, final AdminCommand command) {
        int commandType = command.commandType();

        // Kill switch (7-9) and read-only queries (14+) are exempt
        if (commandType >= 7 && commandType <= 9) {
            return true;
        }
        // Apply rate limit only to state-mutating commands 1-6, 10-13
        // commandType >= 1 && commandType <= 13 (excluding kill switch 7-9 already exempted above)
        if (commandType < 1 || commandType > 13) {
            return true;
        }

        TokenBucket bucket = buckets.computeIfAbsent(connectionId, (_) -> new TokenBucket(commandRateLimit));
        return bucket.tryConsume();
    }

    /// Simple token bucket for rate limiting.
    private static class TokenBucket {

        private final int maxTokens;
        private final AtomicLong lastRefillNanos = new AtomicLong(System.nanoTime());
        private volatile double tokens;

        TokenBucket(final int maxTokensArg) {
            this.maxTokens = maxTokensArg;
            this.tokens = maxTokensArg;
        }

        synchronized boolean tryConsume() {
            refill();
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }

        private void refill() {
            long now = System.nanoTime();
            long elapsed = now - lastRefillNanos.get();
            double tokensToAdd = elapsed * maxTokens / 1_000_000_000.0;
            tokens = Math.min(maxTokens, tokens + tokensToAdd);
            lastRefillNanos.set(now);
        }
    }
}
