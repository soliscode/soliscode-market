package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.pre-trade.*` pre-trade validation settings (T-0145 — formerly
/// the `MarketProperties.PreTrade` nested record).
///
/// @param maxRestingOrders max resting orders per session (Rule R-2); 0 or absent for the default,
///        1,000
/// @param priceBand price band settings
/// @param tradingHours trading hours settings
/// @param maxGtdDays how many calendar days ahead a good-till-date order's expiry may fall
///        (F-004 Rule T-4); absent or not positive for no limit
/// @param maxFirmRestingOrders max resting orders per firm, across its sessions (Rule R-2,
///        T-0260); absent or not positive for no limit
/// @param maxVenueRestingOrders max resting orders for the whole venue (Rule R-2, T-0260); absent
///        for the matching layer's `order-state-pool-size`, which it must not exceed; not positive
///        for no limit
@ConfigurationProperties(prefix = "market.pre-trade")
public record PreTradeProperties(
        int maxRestingOrders,
        @Nullable PriceBand priceBand,
        @Nullable TradingHours tradingHours,
        @Nullable Integer maxGtdDays,
        @Nullable Integer maxFirmRestingOrders,
        @Nullable Integer maxVenueRestingOrders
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
