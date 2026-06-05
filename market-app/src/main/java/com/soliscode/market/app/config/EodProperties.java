package com.soliscode.market.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.eod.*` end-of-day settings (T-0145 — formerly the
/// `MarketProperties.Eod` nested record).
///
/// @param outputDir settlement output directory
/// @param adminCutTime admin cut time (HH:mm)
/// @param timezone IANA timezone
/// @param continuousSettlementEnabled whether continuous settlement is on
@ConfigurationProperties(prefix = "market.eod")
public record EodProperties(
        String outputDir,
        String adminCutTime,
        String timezone,
        boolean continuousSettlementEnabled
) {}
