/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.session.MarketOrderNoReference;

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
/// @param marketOrderNotional how a market order with no reference price counts against the
///        notional limits (T-0289); absent for the default, REJECT
@ConfigurationProperties(prefix = "market.pre-trade")
public record PreTradeProperties(
        int maxRestingOrders,
        @Nullable PriceBand priceBand,
        @Nullable TradingHours tradingHours,
        @Nullable Integer maxGtdDays,
        @Nullable Integer maxFirmRestingOrders,
        @Nullable Integer maxVenueRestingOrders,
        @Nullable MarketOrderNotional marketOrderNotional
) {

    /// Canonical constructor: `@ConstructorBinding` is required because the record declares a
    /// convenience constructor; without it Spring binds nothing.
    @ConstructorBinding
    public PreTradeProperties { }

    /// The settings before T-0289: a market order with no reference price is refused.
    ///
    /// @param maxRestingOrdersArg      max resting orders per session
    /// @param priceBandArg             price band settings
    /// @param tradingHoursArg          trading hours settings
    /// @param maxGtdDaysArg            good-till-date horizon in days
    /// @param maxFirmRestingOrdersArg  max resting orders per firm
    /// @param maxVenueRestingOrdersArg max resting orders for the venue
    public PreTradeProperties(final int maxRestingOrdersArg, final @Nullable PriceBand priceBandArg,
                              final @Nullable TradingHours tradingHoursArg, final @Nullable Integer maxGtdDaysArg,
                              final @Nullable Integer maxFirmRestingOrdersArg,
                              final @Nullable Integer maxVenueRestingOrdersArg) {
        this(maxRestingOrdersArg, priceBandArg, tradingHoursArg, maxGtdDaysArg, maxFirmRestingOrdersArg,
                maxVenueRestingOrdersArg, null);
    }

    /// The no-reference rule in force: the configured one, or REJECT when absent.
    ///
    /// @return the rule
    public MarketOrderNoReference marketOrderNoReference() {
        MarketOrderNotional m = marketOrderNotional;
        return m != null && m.noReference() != null ? m.noReference() : MarketOrderNoReference.REJECT;
    }

    /// `market.pre-trade.market-order-notional.*` (T-0289).
    ///
    /// @param noReference what a market order counts at against the notional limits when it has no
    ///        reference price (no collar bound or best opposite price, and no last trade or seeded
    ///        previous close): REJECT (the default) refuses it, as real venues do; MAX_PRICE counts
    ///        it at the instrument's max-price, the most it can fill at, and refuses it when the
    ///        instrument has none; ALLOW counts it as 0
    public record MarketOrderNotional(@Nullable MarketOrderNoReference noReference) { }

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
