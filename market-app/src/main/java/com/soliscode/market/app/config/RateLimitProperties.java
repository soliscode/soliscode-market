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

    /// Message type weight factors for rate limiting. A weight left out is 1, whether or not the
    /// others are given (T-0280); 0 makes that message type free.
    ///
    /// @param newOrder new order weight
    /// @param cancel cancel weight
    /// @param cancelReplace cancel-replace weight
    /// @param quoteRequest quote request weight
    /// @param quote quote weight
    /// @param quoteResponse quote response weight
    /// @param quoteCancel quote cancel weight
    public record Weights(
            Double newOrder,
            Double cancel,
            Double cancelReplace,
            Double quoteRequest,
            Double quote,
            Double quoteResponse,
            Double quoteCancel
    ) {
        /// The weight of a message type left out.
        public static final double DEFAULT_WEIGHT = 1.0;

        /// Applies the defaults.
        public Weights {
            newOrder = orDefault(newOrder);
            cancel = orDefault(cancel);
            cancelReplace = orDefault(cancelReplace);
            quoteRequest = orDefault(quoteRequest);
            quote = orDefault(quote);
            quoteResponse = orDefault(quoteResponse);
            quoteCancel = orDefault(quoteCancel);
        }

        private static Double orDefault(final @Nullable Double weight) {
            return weight != null ? weight : DEFAULT_WEIGHT;
        }
    }

    /// Order-to-trade ratio monitoring settings.
    ///
    /// @param windowSeconds monitoring window in seconds; 0 or less means the default, 60, whether or
    ///                      not the block's other settings are given (T-0280)
    /// @param maxRatio max allowed ratio
    /// @param action action when ratio exceeded
    public record Otr(
            int windowSeconds,
            @Nullable Double maxRatio,
            @Nullable OtrAction action
    ) {
        /// The default of `window-seconds`.
        public static final int DEFAULT_WINDOW_SECONDS = 60;

        /// Applies the default.
        public Otr {
            windowSeconds = windowSeconds > 0 ? windowSeconds : DEFAULT_WINDOW_SECONDS;
        }
    }
}
