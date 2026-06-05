package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

import com.soliscode.market.session.RateLimitChecker.OtrAction;

/// `market.rate-limit.*` rate limiting settings (T-0145 — formerly the
/// `MarketProperties.RateLimit` nested record).
///
/// @param enabled whether rate limiting is enabled
/// @param session per-session rate limit settings
/// @param firm per-firm rate limit settings
/// @param weights message type weights
/// @param warningThresholdPct warning threshold percentage
/// @param otr order-to-trade ratio settings
@ConfigurationProperties(prefix = "market.rate-limit")
public record RateLimitProperties(
        boolean enabled,
        @Nullable Session session,
        @Nullable Firm firm,
        @Nullable Weights weights,
        @Nullable Double warningThresholdPct,
        @Nullable Otr otr
) {
    /// Per-session token bucket settings.
    ///
    /// @param capacity bucket capacity
    /// @param refillPerSecond refill rate per second
    public record Session(
            @Nullable Integer capacity,
            @Nullable Integer refillPerSecond
    ) {}

    /// Per-firm token bucket settings.
    ///
    /// @param enabled whether firm rate limiting is enabled
    /// @param capacity bucket capacity
    /// @param refillPerSecond refill rate per second
    /// @param allowLazyBuckets allow lazy bucket creation at runtime
    public record Firm(
            boolean enabled,
            @Nullable Integer capacity,
            @Nullable Integer refillPerSecond,
            boolean allowLazyBuckets
    ) {}

    /// Message type weight factors for rate limiting.
    ///
    /// @param newOrder new order weight
    /// @param cancel cancel weight
    /// @param cancelReplace cancel-replace weight
    /// @param quoteRequest quote request weight
    /// @param quote quote weight
    /// @param quoteResponse quote response weight
    /// @param quoteCancel quote cancel weight
    public record Weights(
            double newOrder,
            double cancel,
            double cancelReplace,
            double quoteRequest,
            double quote,
            double quoteResponse,
            double quoteCancel
    ) {}

    /// Order-to-trade ratio monitoring settings.
    ///
    /// @param windowSeconds monitoring window
    /// @param maxRatio max allowed ratio
    /// @param action action when ratio exceeded
    public record Otr(
            int windowSeconds,
            @Nullable Double maxRatio,
            @Nullable OtrAction action
    ) {}
}
