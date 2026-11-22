/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.risk.*` pre-trade risk limit settings (T-0145 — formerly the
/// `MarketProperties.Risk` nested record).
///
/// @param maxNetLongPosition max net long position
/// @param maxNetShortPosition max net short position
/// @param maxGrossPosition max gross position
/// @param maxDailyQty max daily quantity
/// The four notional limits are in currency × 10,000, whatever the price scale: $10,000,000 is
/// 100,000,000,000 (T-0289). An order's notional is quantity × price × the instrument's contract
/// multiplier, divided by 100 when its price basis is PERCENT_OF_PAR; a market order counts at its
/// reference price. 0 = no limit.
///
/// @param maxDailyNotional max daily notional per account, in currency × 10,000; 0 = no limit
/// @param maxOpenExposure max open exposure per session, in currency × 10,000; 0 = no limit
/// @param maxFirmOpenExposure max open exposure per firm, in currency × 10,000; 0 = no limit
/// @param maxOrderNotional max single order notional, in currency × 10,000; 0 = no limit
/// @param persist risk state persistence settings
@ConfigurationProperties(prefix = "market.risk")
public record RiskProperties(
        long maxNetLongPosition,
        long maxNetShortPosition,
        long maxGrossPosition,
        long maxDailyQty,
        long maxDailyNotional,
        long maxOpenExposure,
        long maxFirmOpenExposure,
        long maxOrderNotional,
        Persist persist
) {
    /// Risk state persistence settings.
    ///
    /// @param enabled whether risk persistence is enabled
    /// @param flushIntervalMs flush interval in milliseconds
    public record Persist(
            boolean enabled,
            int flushIntervalMs
    ) {}
}
