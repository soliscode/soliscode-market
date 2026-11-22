/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
/// @param rfqQuoteWindowType    three-state RFQ window-type override (T-0161)
/// @param rfqMinDealers         three-state MIN_DEALER threshold override (T-0161)
/// @param priceBasis            three-state price-basis override (T-0289)
/// @param contractMultiplier    three-state contract-multiplier override (T-0289)
/// @param rfqQuotePresentation  three-state RFQ quote-presentation override (T-0303)
/// @param rfqDealersPerRequestMin three-state dealers-per-request minimum override (T-0311)
/// @param rfqDealersPerRequestMax three-state dealers-per-request maximum override (T-0311)
/// @param rfqDisclosure         three-state RFQ disclosure-model override (T-0313)
/// @param rfqAnonymousMinDealers three-state anonymous-minimum override (T-0313)
/// @param rfqDealerFeedback      three-state RFQ dealer-feedback override (T-0314)
/// @param rfqShowSizeToDealers three-state RFQ size-disclosure override (T-0312)
/// @param rfqMinQuoteSize three-state RFQ minimum-quote-size override (T-0358)
/// @param rfqQuoteLife three-state RFQ quote-life override (T-0361)
public record GroupUpdate(
        @Nullable String name,
        FieldOverride<String> tradingScheduleJson,
        FieldOverride<Duration> rfqQuoteWindow,
        FieldOverride<Set<String>> rfqDealers,
        FieldOverride<String> priceBandJson,
        FieldOverride<RiskLimitsConfig> riskLimits,
        FieldOverride<Set<TradingMode>> sessionTypeEligibility,
        FieldOverride<RfqWindowType> rfqQuoteWindowType,
        FieldOverride<Integer> rfqMinDealers,
        FieldOverride<PriceBasis> priceBasis,
        FieldOverride<Long> contractMultiplier,
        FieldOverride<QuotePresentation> rfqQuotePresentation,
        FieldOverride<Integer> rfqDealersPerRequestMin,
        FieldOverride<Integer> rfqDealersPerRequestMax,
        FieldOverride<RfqDisclosure> rfqDisclosure,
        FieldOverride<Integer> rfqAnonymousMinDealers,
        FieldOverride<RfqDealerFeedback> rfqDealerFeedback,
        FieldOverride<Boolean> rfqShowSizeToDealers,
        FieldOverride<Long> rfqMinQuoteSize,
        FieldOverride<RfqQuoteLife> rfqQuoteLife
) {

    /// The update before T-0361: the quote life is kept.
    ///
    /// @param nameArg optional new name; `null` means unchanged
    /// @param tradingScheduleJsonArg three-state schedule override
    /// @param rfqQuoteWindowArg three-state RFQ quote-window override
    /// @param rfqDealersArg three-state RFQ dealer allow-list
    /// @param priceBandJsonArg three-state price-band override
    /// @param riskLimitsArg three-state risk-limit overrides
    /// @param sessionTypeEligibilityArg three-state session-type eligibility
    /// @param rfqQuoteWindowTypeArg three-state RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg three-state MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg three-state price-basis override (T-0289)
    /// @param contractMultiplierArg three-state contract-multiplier override (T-0289)
    /// @param rfqQuotePresentationArg three-state RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state anonymous-minimum override (T-0313)
    /// @param rfqDealerFeedbackArg three-state RFQ dealer-feedback override (T-0314)
    /// @param rfqShowSizeToDealersArg three-state RFQ size-disclosure override (T-0312)
    /// @param rfqMinQuoteSizeArg three-state RFQ minimum-quote-size override (T-0358)
    public GroupUpdate(final @Nullable String nameArg, final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg, final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg, final FieldOverride<PriceBasis> priceBasisArg,
                       final FieldOverride<Long> contractMultiplierArg,
                       final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                       final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                       final FieldOverride<Integer> rfqAnonymousMinDealersArg,
                       final FieldOverride<RfqDealerFeedback> rfqDealerFeedbackArg,
                       final FieldOverride<Boolean> rfqShowSizeToDealersArg,
                       final FieldOverride<Long> rfqMinQuoteSizeArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, FieldOverride.keep());
    }

    /// The update before T-0358: the minimum quote size is kept.
    ///
    /// @param nameArg optional new name; `null` means unchanged
    /// @param tradingScheduleJsonArg three-state schedule override
    /// @param rfqQuoteWindowArg three-state RFQ quote-window override
    /// @param rfqDealersArg three-state RFQ dealer allow-list
    /// @param priceBandJsonArg three-state price-band override
    /// @param riskLimitsArg three-state risk-limit overrides
    /// @param sessionTypeEligibilityArg three-state session-type eligibility
    /// @param rfqQuoteWindowTypeArg three-state RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg three-state MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg three-state price-basis override (T-0289)
    /// @param contractMultiplierArg three-state contract-multiplier override (T-0289)
    /// @param rfqQuotePresentationArg three-state RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state anonymous-minimum override (T-0313)
    /// @param rfqDealerFeedbackArg three-state RFQ dealer-feedback override (T-0314)
    /// @param rfqShowSizeToDealersArg three-state RFQ size-disclosure override (T-0312)
    public GroupUpdate(final @Nullable String nameArg, final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg, final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg, final FieldOverride<PriceBasis> priceBasisArg,
                       final FieldOverride<Long> contractMultiplierArg,
                       final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                       final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                       final FieldOverride<Integer> rfqAnonymousMinDealersArg,
                       final FieldOverride<RfqDealerFeedback> rfqDealerFeedbackArg,
                       final FieldOverride<Boolean> rfqShowSizeToDealersArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, FieldOverride.keep());
    }

    /// The update before T-0312: the size-disclosure setting is kept.
    ///
    /// @param nameArg optional new name; `null` means unchanged
    /// @param tradingScheduleJsonArg three-state schedule override
    /// @param rfqQuoteWindowArg three-state RFQ quote-window override
    /// @param rfqDealersArg three-state RFQ dealer allow-list
    /// @param priceBandJsonArg three-state price-band override
    /// @param riskLimitsArg three-state risk-limit overrides
    /// @param sessionTypeEligibilityArg three-state session-type eligibility
    /// @param rfqQuoteWindowTypeArg three-state RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg three-state MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg three-state price-basis override (T-0289)
    /// @param contractMultiplierArg three-state contract-multiplier override (T-0289)
    /// @param rfqQuotePresentationArg three-state RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state anonymous-minimum override (T-0313)
    /// @param rfqDealerFeedbackArg three-state RFQ dealer-feedback override (T-0314)
    public GroupUpdate(final @Nullable String nameArg, final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg, final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg, final FieldOverride<PriceBasis> priceBasisArg,
                       final FieldOverride<Long> contractMultiplierArg,
                       final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                       final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                       final FieldOverride<Integer> rfqAnonymousMinDealersArg,
                       final FieldOverride<RfqDealerFeedback> rfqDealerFeedbackArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                FieldOverride.keep());
    }

    /// The update before T-0314: the dealer-feedback level is kept.
    ///
    /// @param nameArg optional new name; `null` means unchanged
    /// @param tradingScheduleJsonArg three-state schedule override
    /// @param rfqQuoteWindowArg three-state RFQ quote-window override
    /// @param rfqDealersArg three-state RFQ dealer allow-list
    /// @param priceBandJsonArg three-state price-band override
    /// @param riskLimitsArg three-state risk-limit overrides
    /// @param sessionTypeEligibilityArg three-state session-type eligibility
    /// @param rfqQuoteWindowTypeArg three-state RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg three-state MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg three-state price-basis override (T-0289)
    /// @param contractMultiplierArg three-state contract-multiplier override (T-0289)
    /// @param rfqQuotePresentationArg three-state RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state anonymous-minimum override (T-0313)
    public GroupUpdate(final @Nullable String nameArg, final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg, final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg, final FieldOverride<PriceBasis> priceBasisArg,
                       final FieldOverride<Long> contractMultiplierArg,
                       final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                       final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                       final FieldOverride<Integer> rfqAnonymousMinDealersArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, FieldOverride.keep());
    }

    /// The update before T-0313: the disclosure model and anonymous minimum are kept.
    ///
    /// @param nameArg                  optional new name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    /// @param priceBasisArg            price-basis override
    /// @param contractMultiplierArg    contract-multiplier override
    /// @param rfqQuotePresentationArg  RFQ quote-presentation override
    /// @param rfqDealersPerRequestMinArg dealers-per-request minimum override
    /// @param rfqDealersPerRequestMaxArg dealers-per-request maximum override
    public GroupUpdate(final @Nullable String nameArg,
                       final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg,
                       final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg,
                       final FieldOverride<PriceBasis> priceBasisArg,
                       final FieldOverride<Long> contractMultiplierArg,
                       final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                       final FieldOverride<Integer> rfqDealersPerRequestMaxArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, FieldOverride.keep(), FieldOverride.keep());
    }

    /// The update before T-0311: the dealers-per-request bounds are kept.
    ///
    /// @param nameArg                  optional new name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    /// @param priceBasisArg            price-basis override
    /// @param contractMultiplierArg    contract-multiplier override
    /// @param rfqQuotePresentationArg  RFQ quote-presentation override
    public GroupUpdate(final @Nullable String nameArg,
                       final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg,
                       final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg,
                       final FieldOverride<PriceBasis> priceBasisArg,
                       final FieldOverride<Long> contractMultiplierArg,
                       final FieldOverride<QuotePresentation> rfqQuotePresentationArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, FieldOverride.keep(), FieldOverride.keep());
    }

    /// The update before T-0303: the RFQ quote presentation is kept.
    ///
    /// @param nameArg                  optional new name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    /// @param priceBasisArg            price-basis override
    /// @param contractMultiplierArg    contract-multiplier override
    public GroupUpdate(final @Nullable String nameArg,
                       final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg,
                       final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg,
                       final FieldOverride<PriceBasis> priceBasisArg,
                       final FieldOverride<Long> contractMultiplierArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, FieldOverride.keep());
    }

    /// The update before T-0289: the price basis and contract multiplier are kept.
    ///
    /// @param nameArg                  optional new name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    public GroupUpdate(final @Nullable String nameArg,
                       final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg,
                       final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                       final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                       final FieldOverride<Integer> rfqMinDealersArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg,
                FieldOverride.keep(), FieldOverride.keep());
    }

    /// Back-compatible constructor without the T-0161 RFQ window-type /
    /// min-dealers fields (they default to `keep()`).
    ///
    /// @param nameArg                  optional new name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    public GroupUpdate(final @Nullable String nameArg,
                       final FieldOverride<String> tradingScheduleJsonArg,
                       final FieldOverride<Duration> rfqQuoteWindowArg,
                       final FieldOverride<Set<String>> rfqDealersArg,
                       final FieldOverride<String> priceBandJsonArg,
                       final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                       final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg) {
        this(nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep());
    }

    /// Returns true if every field is unchanged — i.e. the update is a no-op.
    ///
    /// @return `true` when no field is set and the update would change nothing
    public boolean isEmpty() {
        return name == null && keepsTradingFields() && keepsRfqFields();
    }

    private boolean keepsTradingFields() {
        return tradingScheduleJson.isKeep()
                && priceBandJson.isKeep()
                && riskLimits.isKeep()
                && sessionTypeEligibility.isKeep()
                && priceBasis.isKeep()
                && contractMultiplier.isKeep();
    }

    private boolean keepsRfqFields() {
        return rfqQuoteWindow.isKeep()
                && rfqDealers.isKeep()
                && rfqQuoteWindowType.isKeep()
                && rfqMinDealers.isKeep()
                && rfqQuotePresentation.isKeep()
                && rfqDealersPerRequestMin.isKeep()
                && rfqDealersPerRequestMax.isKeep()
                && rfqDisclosure.isKeep()
                && rfqAnonymousMinDealers.isKeep()
                && rfqDealerFeedback.isKeep()
                && rfqShowSizeToDealers.isKeep()
                && rfqMinQuoteSize.isKeep()
                && rfqQuoteLife.isKeep();
    }
}
