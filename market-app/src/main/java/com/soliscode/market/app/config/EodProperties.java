/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;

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
/// @param closeTimeout T-0523 (ADR 061, section 3): how long a run waits for every matching shard's
///        answer to its close before it answers `WAITING`; absent for 30 s
@ConfigurationProperties(prefix = "market.eod")
public record EodProperties(
        String outputDir,
        String adminCutTime,
        String timezone,
        @Nullable String settlementMode,
        @Nullable String trigger,
        @Nullable Duration closeTimeout
) {

    /// The default of [#closeTimeout].
    public static final Duration DEFAULT_CLOSE_TIMEOUT = Duration.ofSeconds(30);

    /// [#closeTimeout], or its default.
    ///
    /// @return the timeout
    public Duration closeTimeoutOrDefault() {
        return closeTimeout == null || closeTimeout.isNegative() || closeTimeout.isZero() ? DEFAULT_CLOSE_TIMEOUT
                : closeTimeout;
    }
}
