package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.risk.*` pre-trade risk limit settings (T-0145 — formerly the
/// `MarketProperties.Risk` nested record).
///
/// @param maxNetLongPosition max net long position
/// @param maxNetShortPosition max net short position
/// @param maxGrossPosition max gross position
/// @param maxDailyQty max daily quantity
/// @param maxDailyNotional max daily notional
/// @param maxOpenExposure max open exposure per session
/// @param maxFirmOpenExposure max open exposure per firm
/// @param maxOrderNotional max single order notional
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
