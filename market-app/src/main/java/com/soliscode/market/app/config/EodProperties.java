/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/// `market.eod.*` end-of-day settings (T-0145 — formerly the
/// `MarketProperties.Eod` nested record).
///
/// @param outputDir settlement output directory
/// @param adminCutTime admin cut time (HH:mm)
/// @param timezone IANA timezone
/// @param settlementMode T-0253: `EOD_BATCH` (default) or `CONTINUOUS`, for every instrument that
///        does not set its own `eod.settlement-mode` (Rules EOD-5, EOD-13; [SettlementModes])
/// @param trigger what starts the end-of-day run: `SCHEDULE` (default; every instrument's trading
///        day has ended), `MANUAL` (only the admin command) (T-0238), or `ADMIN_CUT` (at
///        `market.eod.admin-cut-time` each trading day; T-0248)
/// @param stateDir where the last completed business date is recorded; absent for the default
///        (beside the snapshot directory when persistence is enabled, otherwise in memory)
@ConfigurationProperties(prefix = "market.eod")
public record EodProperties(
        String outputDir,
        String adminCutTime,
        String timezone,
        @Nullable String settlementMode,
        @Nullable String trigger,
        @Nullable String stateDir
) {}
