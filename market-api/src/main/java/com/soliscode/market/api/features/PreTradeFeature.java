/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.features;

/// Pre-trade behaviours. Disabling a value silently skips the
/// corresponding engine step — there is no participant-visible reject
/// (Rule R-06).
///
/// See `docs/system-design/features/034-feature-catalog/requirements.md` §2.11.
public enum PreTradeFeature implements CatalogValue {
    /// SMP — cancel aggressor / cancel resting / cancel both on a
    /// self-trade detected by `SelfMatchPreventionID (tag 7928)`.
    SELF_MATCH_PREVENTION(new FeatureStatus.Unimplemented("T-0027")),
    /// Reg-SHO uptick rule on short sells. Requires SELL_SHORT.
    SHORT_SALE_PRICE_TEST(new FeatureStatus.Unimplemented("T-0026")),
    /// Per-instrument price collar / band check.
    PRICE_BAND(FeatureStatus.implemented()),
    /// Position limits (Feature 018).
    POSITION_LIMITS(FeatureStatus.implemented()),
    /// Daily volume limits (Feature 018).
    DAILY_VOLUME_LIMITS(FeatureStatus.implemented()),
    /// Open exposure limits (Feature 018).
    OPEN_EXPOSURE_LIMITS(FeatureStatus.implemented()),
    /// Per-session and per-firm rate limiting (Feature 027).
    RATE_LIMITING(FeatureStatus.implemented()),
    /// Duplicate `ClOrdID` detection per session (Feature 005, Rule D-1).
    DUPLICATE_CLORDID_CHECK(FeatureStatus.implemented()),
    /// Firm-level wash-trade prevention (cross-session same-firm SMP).
    /// Requires SELF_MATCH_PREVENTION.
    WASH_TRADE_PREVENTION(new FeatureStatus.Unimplemented("T-0027"));

    private final FeatureStatus status;

    PreTradeFeature(final FeatureStatus statusArg) {
        this.status = statusArg;
    }

    @Override
    public FeatureStatus status() {
        return status;
    }

    @Override
    public FeatureCategory category() {
        return FeatureCategory.PRE_TRADE;
    }
}
