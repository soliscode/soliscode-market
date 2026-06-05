package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.pre-trade.*` pre-trade validation settings (T-0145 — formerly
/// the `MarketProperties.PreTrade` nested record).
///
/// @param maxRestingOrders max resting orders per session
/// @param priceBand price band settings
/// @param tradingHours trading hours settings
@ConfigurationProperties(prefix = "market.pre-trade")
public record PreTradeProperties(
        int maxRestingOrders,
        @Nullable PriceBand priceBand,
        @Nullable TradingHours tradingHours
) {
    /// Price band validation settings.
    ///
    /// @param enabled whether price bands are enabled
    /// @param reference price band reference source
    /// @param widthBps band width in basis points
    public record PriceBand(
            boolean enabled,
            PriceBandReference reference,
            int widthBps
    ) {
        /// Price band reference source.
        public enum PriceBandReference {
            /// Use last trade price.
            LAST_TRADE,
            /// Use best opposite price.
            BEST_OPPOSITE
        }
    }

    /// Trading hours configuration.
    ///
    /// @param open market open time
    /// @param close market close time
    /// @param timezone IANA timezone
    public record TradingHours(
            String open,
            String close,
            String timezone
    ) {}
}
