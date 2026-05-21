package com.soliscode.market.api;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Pre-computed resolved configuration for one instrument across the
/// closed `GroupableField` set.
///
/// Cached per-instrument by `InstrumentEffectiveConfigResolver`; replaced
/// atomically when (a) the instrument's group assignment changes,
/// (b) the assigned group's config changes, or (c) a venue default flips.
/// Hot-path consumers read this record via
/// `InstrumentEffectiveConfigResolver.effectiveValue(int, GroupableField<T>)`
/// — lock-free, allocation-free, and safe under concurrent rebuild
/// because `ConcurrentHashMap.put` provides the necessary
/// release/acquire semantics.
///
/// `sourceTier` records, per field, which of `INSTRUMENT` / `GROUP` /
/// `VENUE` produced the value. Used by admin tooling and tests for
/// introspection; not on any consumer hot path.
///
/// @param instrumentId             the instrument this snapshot describes
/// @param groupId                  the group the instrument is assigned to
/// @param tradingScheduleJson      resolved schedule (opaque JSON), or null
///                                 when no override at any tier
/// @param rfqQuoteWindow           resolved RFQ quote-window duration
/// @param rfqDealers               resolved RFQ dealer allow-list
/// @param priceBandJson            resolved price-band config (opaque JSON)
/// @param riskLimits               resolved risk-limit overrides
/// @param sessionTypeEligibility   resolved session-type eligibility
/// @param sourceTier               per-field origin metadata for
///                                 introspection
public record InstrumentEffectiveConfig(
        int instrumentId,
        String groupId,
        @Nullable String tradingScheduleJson,
        Duration rfqQuoteWindow,
        Set<String> rfqDealers,
        @Nullable String priceBandJson,
        RiskLimitsConfig riskLimits,
        Set<TradingMode> sessionTypeEligibility,
        Map<GroupableField<?>, ResolutionTier> sourceTier
) {

    /// Returns the resolved value for the given typed field.
    ///
    /// The cast to `T` is unchecked at runtime; it is safe because
    /// `GroupableField<T>` constants are the only producers and each
    /// is bound to exactly one record component above.
    ///
    /// @param field the typed field constant
    /// @param <T>   the field's value type
    /// @return the resolved value (may be null only for nullable fields
    ///         such as `TRADING_SCHEDULE_JSON` / `PRICE_BAND_JSON`)
    @SuppressWarnings("unchecked")
    public <T> @Nullable T value(final GroupableField<T> field) {
        if (field == GroupableField.TRADING_SCHEDULE_JSON) {
            return (T) tradingScheduleJson;
        }
        if (field == GroupableField.RFQ_QUOTE_WINDOW) {
            return (T) rfqQuoteWindow;
        }
        if (field == GroupableField.RFQ_DEALERS) {
            return (T) rfqDealers;
        }
        if (field == GroupableField.PRICE_BAND_JSON) {
            return (T) priceBandJson;
        }
        if (field == GroupableField.RISK_LIMITS) {
            return (T) riskLimits;
        }
        if (field == GroupableField.SESSION_TYPE_ELIGIBILITY) {
            return (T) sessionTypeEligibility;
        }
        throw new IllegalArgumentException("unknown GroupableField: " + field);
    }
}
