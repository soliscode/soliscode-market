package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.eod.*` end-of-day settings (T-0145 — formerly the
/// `MarketProperties.Eod` nested record).
///
/// @param outputDir settlement output directory
/// @param adminCutTime admin cut time (HH:mm)
/// @param timezone IANA timezone
/// @param continuousSettlementEnabled whether continuous settlement is on
/// @param trigger what starts the end-of-day run: `SCHEDULE` (default; every instrument's trading
///        day has ended) or `MANUAL` (only the admin command) (T-0238)
/// @param stateDir where the last completed business date is recorded; absent for the default
///        (beside the snapshot directory when persistence is enabled, otherwise in memory)
@ConfigurationProperties(prefix = "market.eod")
public record EodProperties(
        String outputDir,
        String adminCutTime,
        String timezone,
        boolean continuousSettlementEnabled,
        @Nullable String trigger,
        @Nullable String stateDir
) {}
