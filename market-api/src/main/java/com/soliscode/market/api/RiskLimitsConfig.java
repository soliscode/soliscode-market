/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Per-instrument or per-group risk-limit overrides.
///
/// Placeholder shape for Feature 033 — the full schema is owned by
/// Feature 018 (Pre-Trade Risk Limits). Sub-fields land when F-018
/// stabilizes; v1 ships with three representative fields so the
/// `InstrumentEffectiveConfigResolver` and consumer wiring are
/// exercised end-to-end.
///
/// All fields are nullable; null means "no override at this tier" and
/// resolution falls through to the next tier.
///
/// @param maxOrderNotional optional cap on a single order's notional value
/// @param maxDailyNotional optional cap on cumulative daily notional
/// @param maxOrderRate     optional cap on order rate (orders per second)
public record RiskLimitsConfig(
        @Nullable Long maxOrderNotional,
        @Nullable Long maxDailyNotional,
        @Nullable Integer maxOrderRate
) {

    /// All-fields-null sentinel — equivalent to "no overrides at this tier."
    public static final RiskLimitsConfig EMPTY = new RiskLimitsConfig(null, null, null);

    /// Returns true if every field is null.
    ///
    /// @return `true` when no risk-limit override is set at this tier
    public boolean isEmpty() {
        return maxOrderNotional == null && maxDailyNotional == null && maxOrderRate == null;
    }
}
