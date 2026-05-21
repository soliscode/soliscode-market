package com.soliscode.market.api;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// A venue-wide grouping of instruments that share configuration.
///
/// Each instrument belongs to exactly one group via its `groupId` field.
/// Group-level fields override venue defaults and are themselves overridden
/// by per-instrument overrides — see `InstrumentEffectiveConfigResolver`
/// for the three-tier resolution algorithm (instrument → group → venue).
///
/// All group-level fields are nullable; null means "no override at the
/// group tier" and resolution falls through to the venue default.
///
/// **Field semantics:**
/// - `groupId` — stable string identity; non-blank, alnum + `_` + `-`. The
///   reserved value `"DEFAULT"` denotes the implicit group used when an
///   instrument has no explicit assignment; the DEFAULT group is
///   auto-materialized in memory and is never persisted on the wire.
/// - `name` — operator-readable display name; non-blank.
/// - `tradingScheduleJson` — optional schedule override carried as a JSON
///   payload (the actual `TradingScheduleConfig` type lives in
///   `market-app`; this field is opaque from `market-api`'s perspective).
/// - `rfqQuoteWindow` — optional RFQ quote-window override.
/// - `rfqDealers` — optional RFQ dealer allow-list (CompId set).
/// - `priceBandJson` — optional price-band parameters as JSON.
/// - `riskLimits` — optional risk-limit overrides; sub-schema owned by
///   F-018 (currently a placeholder).
/// - `sessionTypeEligibility` — optional eligibility filter
///   (`ORDER`, `RFQ`, `BOTH`).
/// - `createdAtNanos` — wall-clock nanos of creation (0 for YAML seed).
/// - `updatedAtNanos` — wall-clock nanos of the most recent mutation.
///
/// @param groupId               stable group identifier (non-blank)
/// @param name                  operator-readable group name (non-blank)
/// @param tradingScheduleJson   optional schedule override (opaque JSON)
/// @param rfqQuoteWindow        optional RFQ quote-window override
/// @param rfqDealers            optional RFQ dealer allow-list
/// @param priceBandJson         optional price-band override (opaque JSON)
/// @param riskLimits            optional risk-limit overrides
/// @param sessionTypeEligibility optional session-type eligibility
/// @param createdAtNanos        wall-clock nanos of creation
/// @param updatedAtNanos        wall-clock nanos of the most recent mutation
public record InstrumentGroup(
        String groupId,
        String name,
        @Nullable String tradingScheduleJson,
        @Nullable Duration rfqQuoteWindow,
        @Nullable Set<String> rfqDealers,
        @Nullable String priceBandJson,
        @Nullable RiskLimitsConfig riskLimits,
        @Nullable Set<TradingMode> sessionTypeEligibility,
        long createdAtNanos,
        long updatedAtNanos
) {

    /// Reserved group ID for the implicit default group.
    public static final String DEFAULT_GROUP_ID = "DEFAULT";

    /// Compact constructor validating identity and shape.
    public InstrumentGroup {
        Objects.requireNonNull(groupId, "groupId");
        if (groupId.isBlank()) {
            throw new IllegalArgumentException("groupId must not be blank");
        }
        if (!isValidGroupId(groupId)) {
            throw new IllegalArgumentException(
                    "groupId must be alphanumeric with '_' or '-': " + groupId);
        }
        Objects.requireNonNull(name, "name");
        if (name.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
    }

    /// Returns a copy with the given trading-schedule JSON; null clears the
    /// override.
    public InstrumentGroup withTradingScheduleJson(final @Nullable String json, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, json, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ quote window; null clears the override.
    public InstrumentGroup withRfqQuoteWindow(final @Nullable Duration window, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, window, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ dealer allow-list; null clears the override.
    public InstrumentGroup withRfqDealers(final @Nullable Set<String> dealers, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, dealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given price-band JSON; null clears the override.
    public InstrumentGroup withPriceBandJson(final @Nullable String json, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                json, riskLimits, sessionTypeEligibility,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given risk limits; null clears the override.
    public InstrumentGroup withRiskLimits(final @Nullable RiskLimitsConfig limits, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, limits, sessionTypeEligibility,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given session-type eligibility; null clears the override.
    public InstrumentGroup withSessionTypeEligibility(final @Nullable Set<TradingMode> eligibility,
                                                       final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, eligibility,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given name.
    public InstrumentGroup withName(final String newName, final long timestampNanos) {
        Objects.requireNonNull(newName, "name");
        if (newName.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        return new InstrumentGroup(groupId, newName, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                createdAtNanos, timestampNanos);
    }

    private static boolean isValidGroupId(final String id) {
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
