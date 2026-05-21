package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

/// Per-session holder for rate-limit state (Feature 027).
///
/// Created at Logon via `SessionHandler.onLogon()` using per-session override config
/// or global config. If neither is configured, both fields are `null` and
/// `RateLimitChecker` returns `null` immediately (rate limiting disabled for this
/// session). Discarded at Logout.
///
/// Thread safety: single-session-thread (T1) — no synchronization needed.
public final class SessionRateLimitContext {

    private final @Nullable WeightedTokenBucket tokenBucket;
    private final @Nullable OrderToTradeMonitor otrMonitor;

    /// Creates a rate-limit context for a single session.
    ///
    /// @param tokenBucketArg per-session token bucket; `null` if
    ///        session rate limiting disabled
    /// @param otrMonitorArg per-session OTR tracker; `null` if OTR
    ///        check disabled
    public SessionRateLimitContext(final @Nullable WeightedTokenBucket tokenBucketArg,
                                   final @Nullable OrderToTradeMonitor otrMonitorArg) {
        this.tokenBucket = tokenBucketArg;
        this.otrMonitor = otrMonitorArg;
    }

    /// Returns the session token bucket, or `null` if session rate
    /// limiting is disabled.
    ///
    /// @return the token bucket, or `null`
    public @Nullable WeightedTokenBucket tokenBucket() {
        return tokenBucket;
    }

    /// Returns the OTR monitor, or `null` if OTR checking is
    /// disabled.
    ///
    /// @return the OTR monitor, or `null`
    public @Nullable OrderToTradeMonitor otrMonitor() {
        return otrMonitor;
    }
}
