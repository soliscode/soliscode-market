package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Partial-update DTO for `InstrumentGroupService.updateGroup(id, GroupUpdate, ...)`.
///
/// Each three-state field uses a `FieldOverride` wrapper:
/// - `FieldOverride.keep()` → field unchanged
/// - `FieldOverride.clear()` → clear the override (revert to venue default
///   for instruments without their own per-instrument override)
/// - `FieldOverride.set(value)` → set the override to `value`
///
/// `groupId` is not mutable via update; rename requires create-then-delete
/// so cross-process consumers don't see torn state during reassignment.
///
/// @param name                  optional new name; `null` means unchanged
/// @param tradingScheduleJson   three-state schedule override
/// @param rfqQuoteWindow        three-state RFQ quote-window override
/// @param rfqDealers            three-state RFQ dealer allow-list
/// @param priceBandJson         three-state price-band override
/// @param riskLimits            three-state risk-limit overrides
/// @param sessionTypeEligibility three-state session-type eligibility
public record GroupUpdate(
        @Nullable String name,
        FieldOverride<String> tradingScheduleJson,
        FieldOverride<Duration> rfqQuoteWindow,
        FieldOverride<Set<String>> rfqDealers,
        FieldOverride<String> priceBandJson,
        FieldOverride<RiskLimitsConfig> riskLimits,
        FieldOverride<Set<TradingMode>> sessionTypeEligibility
) {

    /// Returns true if every field is unchanged — i.e. the update is a no-op.
    public boolean isEmpty() {
        return name == null
                && tradingScheduleJson.isKeep()
                && rfqQuoteWindow.isKeep()
                && rfqDealers.isKeep()
                && priceBandJson.isKeep()
                && riskLimits.isKeep()
                && sessionTypeEligibility.isKeep();
    }
}
