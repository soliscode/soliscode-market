/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Partial-update DTO for `InstrumentService.updateInstrument(id, InstrumentUpdate, ...)`.
///
/// The static instrument-config fields (`tickSize`, prices, `tradingMode`,
/// `groupId`, …) are plain nullable — null means "leave unchanged." Halt and
/// suspend state are mutated through dedicated `haltInstrument` /
/// `resumeInstrument` / `suspendInstrument` / `unsuspendInstrument` commands —
/// those are audit-trail-distinct operations that must not be bundled into
/// this DTO.
///
/// The per-instrument (Tier 1) effective-config override fields (Feature 033 /
/// T-0162) use the three-state [FieldOverride] wrapper:
/// - `FieldOverride.keep()` → override unchanged
/// - `FieldOverride.clear()` → drop the instrument-level override (fall through
///   to the group → venue tiers in `InstrumentEffectiveConfigResolver`)
/// - `FieldOverride.set(value)` → set the instrument-level override to `value`
///
/// @param tickSize           new tick size (fixed-point × 10,000); null = unchanged
/// @param minPrice           new minimum price; null = unchanged
/// @param maxPrice           new maximum price; null = unchanged
/// @param lotSize            new lot size; null = unchanged
/// @param maxOrderSize       new maximum order size; null = unchanged
/// @param tradingMode        new trading mode; null = unchanged
/// @param minQty             new minimum quantity; null = unchanged
/// @param maxQty             new maximum quantity; null = unchanged
/// @param priceBandEnabled   new price-band flag; null = unchanged
/// @param priceBandReference new price-band reference; null = unchanged
/// @param priceBandWidthBps  new price-band width in bps; null = unchanged
/// @param minDisplayQty      new minimum display quantity; null = unchanged
/// @param groupId            new group assignment (Feature 033); null = unchanged
/// @param tradingScheduleJson    three-state instrument-level schedule override
/// @param rfqQuoteWindow         three-state instrument-level RFQ quote-window override
/// @param rfqDealers             three-state instrument-level RFQ dealer allow-list override
/// @param priceBandJson          three-state instrument-level price-band override
/// @param riskLimits             three-state instrument-level risk-limit override
/// @param sessionTypeEligibility three-state instrument-level session-type eligibility override
/// @param rfqQuoteWindowType     three-state instrument-level RFQ window-type override
/// @param rfqMinDealers          three-state instrument-level MIN_DEALER threshold override
/// @param priceBasis             three-state instrument-level price-basis override (T-0289)
/// @param contractMultiplier     three-state instrument-level contract-multiplier override (T-0289)
/// @param reference              three-state reference data (Feature 041, T-0294): keep, clear
///                               (`InstrumentReference.NONE`), or set
/// @param rfqQuotePresentation   three-state instrument-level RFQ quote-presentation override (T-0303)
/// @param rfqDealersPerRequestMin three-state instrument-level dealers-per-request minimum override (T-0311)
/// @param rfqDealersPerRequestMax three-state instrument-level dealers-per-request maximum override (T-0311)
/// @param rfqDisclosure          three-state instrument-level RFQ disclosure-model override (T-0313)
/// @param rfqAnonymousMinDealers three-state instrument-level anonymous-minimum override (T-0313)
/// @param rfqDealerFeedback      three-state instrument-level RFQ dealer-feedback override (T-0314)
/// @param rfqShowSizeToDealers three-state instrument-level RFQ size-disclosure override (T-0312)
/// @param rfqMinQuoteSize three-state instrument-level RFQ minimum-quote-size override (T-0358)
/// @param rfqQuoteLife three-state instrument-level RFQ quote-life override (T-0361)
public record InstrumentUpdate(
        @Nullable Long tickSize,
        @Nullable Long minPrice,
        @Nullable Long maxPrice,
        @Nullable Long lotSize,
        @Nullable Long maxOrderSize,
        @Nullable TradingMode tradingMode,
        @Nullable Long minQty,
        @Nullable Long maxQty,
        @Nullable Boolean priceBandEnabled,
        @Nullable String priceBandReference,
        @Nullable Integer priceBandWidthBps,
        @Nullable Long minDisplayQty,
        @Nullable String groupId,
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
        FieldOverride<InstrumentReference> reference,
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
    /// @param tickSizeArg new tick size (fixed-point × 10,000); null = unchanged
    /// @param minPriceArg new minimum price; null = unchanged
    /// @param maxPriceArg new maximum price; null = unchanged
    /// @param lotSizeArg new lot size; null = unchanged
    /// @param maxOrderSizeArg new maximum order size; null = unchanged
    /// @param tradingModeArg new trading mode; null = unchanged
    /// @param minQtyArg new minimum quantity; null = unchanged
    /// @param maxQtyArg new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg new price-band flag; null = unchanged
    /// @param priceBandReferenceArg new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg new minimum display quantity; null = unchanged
    /// @param groupIdArg new group assignment (Feature 033); null = unchanged
    /// @param tradingScheduleJsonArg three-state instrument-level schedule override
    /// @param rfqQuoteWindowArg three-state instrument-level RFQ quote-window override
    /// @param rfqDealersArg three-state instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg three-state instrument-level price-band override
    /// @param riskLimitsArg three-state instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg three-state instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg three-state instrument-level RFQ window-type override
    /// @param rfqMinDealersArg three-state instrument-level MIN_DEALER threshold override
    /// @param priceBasisArg three-state instrument-level price-basis override (T-0289)
    /// @param contractMultiplierArg three-state instrument-level contract-multiplier override (T-0289)
    /// @param referenceArg three-state reference data (Feature 041, T-0294): keep, clear
    /// @param rfqQuotePresentationArg three-state instrument-level RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state instrument-level dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state instrument-level dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state instrument-level RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state instrument-level anonymous-minimum override (T-0313)
    /// @param rfqDealerFeedbackArg three-state instrument-level RFQ dealer-feedback override (T-0314)
    /// @param rfqShowSizeToDealersArg three-state instrument-level RFQ size-disclosure override (T-0312)
    /// @param rfqMinQuoteSizeArg three-state instrument-level RFQ minimum-quote-size override (T-0358)
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg, final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg, final @Nullable Long minDisplayQtyArg,
                            final @Nullable String groupIdArg, final FieldOverride<String> tradingScheduleJsonArg,
                            final FieldOverride<Duration> rfqQuoteWindowArg,
                            final FieldOverride<Set<String>> rfqDealersArg,
                            final FieldOverride<String> priceBandJsonArg,
                            final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                            final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                            final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                            final FieldOverride<Integer> rfqMinDealersArg,
                            final FieldOverride<PriceBasis> priceBasisArg,
                            final FieldOverride<Long> contractMultiplierArg,
                            final FieldOverride<InstrumentReference> referenceArg,
                            final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                            final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                            final FieldOverride<Integer> rfqAnonymousMinDealersArg,
                            final FieldOverride<RfqDealerFeedback> rfqDealerFeedbackArg,
                            final FieldOverride<Boolean> rfqShowSizeToDealersArg,
                            final FieldOverride<Long> rfqMinQuoteSizeArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg, minQtyArg, maxQtyArg,
                priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg, minDisplayQtyArg, groupIdArg,
                tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, referenceArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, FieldOverride.keep());
    }

    /// The update before T-0358: the minimum quote size is kept.
    ///
    /// @param tickSizeArg new tick size (fixed-point × 10,000); null = unchanged
    /// @param minPriceArg new minimum price; null = unchanged
    /// @param maxPriceArg new maximum price; null = unchanged
    /// @param lotSizeArg new lot size; null = unchanged
    /// @param maxOrderSizeArg new maximum order size; null = unchanged
    /// @param tradingModeArg new trading mode; null = unchanged
    /// @param minQtyArg new minimum quantity; null = unchanged
    /// @param maxQtyArg new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg new price-band flag; null = unchanged
    /// @param priceBandReferenceArg new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg new minimum display quantity; null = unchanged
    /// @param groupIdArg new group assignment (Feature 033); null = unchanged
    /// @param tradingScheduleJsonArg three-state instrument-level schedule override
    /// @param rfqQuoteWindowArg three-state instrument-level RFQ quote-window override
    /// @param rfqDealersArg three-state instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg three-state instrument-level price-band override
    /// @param riskLimitsArg three-state instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg three-state instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg three-state instrument-level RFQ window-type override
    /// @param rfqMinDealersArg three-state instrument-level MIN_DEALER threshold override
    /// @param priceBasisArg three-state instrument-level price-basis override (T-0289)
    /// @param contractMultiplierArg three-state instrument-level contract-multiplier override (T-0289)
    /// @param referenceArg three-state reference data (Feature 041, T-0294): keep, clear
    /// @param rfqQuotePresentationArg three-state instrument-level RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state instrument-level dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state instrument-level dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state instrument-level RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state instrument-level anonymous-minimum override (T-0313)
    /// @param rfqDealerFeedbackArg three-state instrument-level RFQ dealer-feedback override (T-0314)
    /// @param rfqShowSizeToDealersArg three-state instrument-level RFQ size-disclosure override (T-0312)
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg, final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg, final @Nullable Long minDisplayQtyArg,
                            final @Nullable String groupIdArg, final FieldOverride<String> tradingScheduleJsonArg,
                            final FieldOverride<Duration> rfqQuoteWindowArg,
                            final FieldOverride<Set<String>> rfqDealersArg,
                            final FieldOverride<String> priceBandJsonArg,
                            final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                            final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                            final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                            final FieldOverride<Integer> rfqMinDealersArg,
                            final FieldOverride<PriceBasis> priceBasisArg,
                            final FieldOverride<Long> contractMultiplierArg,
                            final FieldOverride<InstrumentReference> referenceArg,
                            final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                            final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                            final FieldOverride<Integer> rfqAnonymousMinDealersArg,
                            final FieldOverride<RfqDealerFeedback> rfqDealerFeedbackArg,
                            final FieldOverride<Boolean> rfqShowSizeToDealersArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg, minQtyArg, maxQtyArg,
                priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg, minDisplayQtyArg, groupIdArg,
                tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, referenceArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, FieldOverride.keep());
    }

    /// The update before T-0312: the size-disclosure setting is kept.
    ///
    /// @param tickSizeArg new tick size (fixed-point × 10,000); null = unchanged
    /// @param minPriceArg new minimum price; null = unchanged
    /// @param maxPriceArg new maximum price; null = unchanged
    /// @param lotSizeArg new lot size; null = unchanged
    /// @param maxOrderSizeArg new maximum order size; null = unchanged
    /// @param tradingModeArg new trading mode; null = unchanged
    /// @param minQtyArg new minimum quantity; null = unchanged
    /// @param maxQtyArg new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg new price-band flag; null = unchanged
    /// @param priceBandReferenceArg new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg new minimum display quantity; null = unchanged
    /// @param groupIdArg new group assignment (Feature 033); null = unchanged
    /// @param tradingScheduleJsonArg three-state instrument-level schedule override
    /// @param rfqQuoteWindowArg three-state instrument-level RFQ quote-window override
    /// @param rfqDealersArg three-state instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg three-state instrument-level price-band override
    /// @param riskLimitsArg three-state instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg three-state instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg three-state instrument-level RFQ window-type override
    /// @param rfqMinDealersArg three-state instrument-level MIN_DEALER threshold override
    /// @param priceBasisArg three-state instrument-level price-basis override (T-0289)
    /// @param contractMultiplierArg three-state instrument-level contract-multiplier override (T-0289)
    /// @param referenceArg three-state reference data (Feature 041, T-0294): keep, clear
    /// @param rfqQuotePresentationArg three-state instrument-level RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state instrument-level dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state instrument-level dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state instrument-level RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state instrument-level anonymous-minimum override (T-0313)
    /// @param rfqDealerFeedbackArg three-state instrument-level RFQ dealer-feedback override (T-0314)
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg, final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg, final @Nullable Long minDisplayQtyArg,
                            final @Nullable String groupIdArg, final FieldOverride<String> tradingScheduleJsonArg,
                            final FieldOverride<Duration> rfqQuoteWindowArg,
                            final FieldOverride<Set<String>> rfqDealersArg,
                            final FieldOverride<String> priceBandJsonArg,
                            final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                            final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                            final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                            final FieldOverride<Integer> rfqMinDealersArg,
                            final FieldOverride<PriceBasis> priceBasisArg,
                            final FieldOverride<Long> contractMultiplierArg,
                            final FieldOverride<InstrumentReference> referenceArg,
                            final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                            final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                            final FieldOverride<Integer> rfqAnonymousMinDealersArg,
                            final FieldOverride<RfqDealerFeedback> rfqDealerFeedbackArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg, minQtyArg, maxQtyArg,
                priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg, minDisplayQtyArg, groupIdArg,
                tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, referenceArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                FieldOverride.keep());
    }

    /// The update before T-0314: the dealer-feedback level is kept.
    ///
    /// @param tickSizeArg new tick size (fixed-point × 10,000); null = unchanged
    /// @param minPriceArg new minimum price; null = unchanged
    /// @param maxPriceArg new maximum price; null = unchanged
    /// @param lotSizeArg new lot size; null = unchanged
    /// @param maxOrderSizeArg new maximum order size; null = unchanged
    /// @param tradingModeArg new trading mode; null = unchanged
    /// @param minQtyArg new minimum quantity; null = unchanged
    /// @param maxQtyArg new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg new price-band flag; null = unchanged
    /// @param priceBandReferenceArg new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg new minimum display quantity; null = unchanged
    /// @param groupIdArg new group assignment (Feature 033); null = unchanged
    /// @param tradingScheduleJsonArg three-state instrument-level schedule override
    /// @param rfqQuoteWindowArg three-state instrument-level RFQ quote-window override
    /// @param rfqDealersArg three-state instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg three-state instrument-level price-band override
    /// @param riskLimitsArg three-state instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg three-state instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg three-state instrument-level RFQ window-type override
    /// @param rfqMinDealersArg three-state instrument-level MIN_DEALER threshold override
    /// @param priceBasisArg three-state instrument-level price-basis override (T-0289)
    /// @param contractMultiplierArg three-state instrument-level contract-multiplier override (T-0289)
    /// @param referenceArg three-state reference data (Feature 041, T-0294): keep, clear
    /// @param rfqQuotePresentationArg three-state instrument-level RFQ quote-presentation override (T-0303)
    /// @param rfqDealersPerRequestMinArg three-state instrument-level dealers-per-request minimum override (T-0311)
    /// @param rfqDealersPerRequestMaxArg three-state instrument-level dealers-per-request maximum override (T-0311)
    /// @param rfqDisclosureArg three-state instrument-level RFQ disclosure-model override (T-0313)
    /// @param rfqAnonymousMinDealersArg three-state instrument-level anonymous-minimum override (T-0313)
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg, final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg, final @Nullable Long minDisplayQtyArg,
                            final @Nullable String groupIdArg, final FieldOverride<String> tradingScheduleJsonArg,
                            final FieldOverride<Duration> rfqQuoteWindowArg,
                            final FieldOverride<Set<String>> rfqDealersArg,
                            final FieldOverride<String> priceBandJsonArg,
                            final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                            final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                            final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                            final FieldOverride<Integer> rfqMinDealersArg,
                            final FieldOverride<PriceBasis> priceBasisArg,
                            final FieldOverride<Long> contractMultiplierArg,
                            final FieldOverride<InstrumentReference> referenceArg,
                            final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMaxArg,
                            final FieldOverride<RfqDisclosure> rfqDisclosureArg,
                            final FieldOverride<Integer> rfqAnonymousMinDealersArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg, minQtyArg,
                maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg, minDisplayQtyArg,
                groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, referenceArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, FieldOverride.keep());
    }

    /// The update before T-0313: the disclosure model and anonymous minimum are kept.
    ///
    /// @param tickSizeArg               new tick size; null = unchanged
    /// @param minPriceArg               new minimum price; null = unchanged
    /// @param maxPriceArg               new maximum price; null = unchanged
    /// @param lotSizeArg                new lot size; null = unchanged
    /// @param maxOrderSizeArg           new maximum order size; null = unchanged
    /// @param tradingModeArg            new trading mode; null = unchanged
    /// @param minQtyArg                 new minimum quantity; null = unchanged
    /// @param maxQtyArg                 new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg       new price-band flag; null = unchanged
    /// @param priceBandReferenceArg     new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg      new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg          new minimum display quantity; null = unchanged
    /// @param groupIdArg                new group assignment; null = unchanged
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price-basis override
    /// @param contractMultiplierArg     contract-multiplier override
    /// @param referenceArg              reference-data override
    /// @param rfqQuotePresentationArg   RFQ quote-presentation override
    /// @param rfqDealersPerRequestMinArg dealers-per-request minimum override
    /// @param rfqDealersPerRequestMaxArg dealers-per-request maximum override
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg,
                            final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg,
                            final @Nullable Long minDisplayQtyArg, final @Nullable String groupIdArg,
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
                            final FieldOverride<InstrumentReference> referenceArg,
                            final FieldOverride<QuotePresentation> rfqQuotePresentationArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMinArg,
                            final FieldOverride<Integer> rfqDealersPerRequestMaxArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg,
                priceBasisArg, contractMultiplierArg, referenceArg, rfqQuotePresentationArg,
                rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg, FieldOverride.keep(), FieldOverride.keep());
    }

    /// The update before T-0311: the dealers-per-request bounds are kept.
    ///
    /// @param tickSizeArg               new tick size; null = unchanged
    /// @param minPriceArg               new minimum price; null = unchanged
    /// @param maxPriceArg               new maximum price; null = unchanged
    /// @param lotSizeArg                new lot size; null = unchanged
    /// @param maxOrderSizeArg           new maximum order size; null = unchanged
    /// @param tradingModeArg            new trading mode; null = unchanged
    /// @param minQtyArg                 new minimum quantity; null = unchanged
    /// @param maxQtyArg                 new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg       new price-band flag; null = unchanged
    /// @param priceBandReferenceArg     new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg      new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg          new minimum display quantity; null = unchanged
    /// @param groupIdArg                new group assignment; null = unchanged
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price-basis override
    /// @param contractMultiplierArg     contract-multiplier override
    /// @param referenceArg              reference-data override
    /// @param rfqQuotePresentationArg   RFQ quote-presentation override
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg,
                            final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg,
                            final @Nullable Long minDisplayQtyArg, final @Nullable String groupIdArg,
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
                            final FieldOverride<InstrumentReference> referenceArg,
                            final FieldOverride<QuotePresentation> rfqQuotePresentationArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg,
                priceBasisArg, contractMultiplierArg, referenceArg, rfqQuotePresentationArg,
                FieldOverride.keep(), FieldOverride.keep());
    }

    /// The update before T-0303: the RFQ quote presentation is kept.
    ///
    /// @param tickSizeArg               new tick size; null = unchanged
    /// @param minPriceArg               new minimum price; null = unchanged
    /// @param maxPriceArg               new maximum price; null = unchanged
    /// @param lotSizeArg                new lot size; null = unchanged
    /// @param maxOrderSizeArg           new maximum order size; null = unchanged
    /// @param tradingModeArg            new trading mode; null = unchanged
    /// @param minQtyArg                 new minimum quantity; null = unchanged
    /// @param maxQtyArg                 new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg       new price-band flag; null = unchanged
    /// @param priceBandReferenceArg     new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg      new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg          new minimum display quantity; null = unchanged
    /// @param groupIdArg                new group assignment; null = unchanged
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price-basis override
    /// @param contractMultiplierArg     contract-multiplier override
    /// @param referenceArg              reference-data override
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg,
                            final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg,
                            final @Nullable Long minDisplayQtyArg, final @Nullable String groupIdArg,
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
                            final FieldOverride<InstrumentReference> referenceArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg,
                priceBasisArg, contractMultiplierArg, referenceArg, FieldOverride.keep());
    }

    /// The update before T-0294: the reference data is kept.
    ///
    /// @param tickSizeArg               new tick size; null = unchanged
    /// @param minPriceArg               new minimum price; null = unchanged
    /// @param maxPriceArg               new maximum price; null = unchanged
    /// @param lotSizeArg                new lot size; null = unchanged
    /// @param maxOrderSizeArg           new maximum order size; null = unchanged
    /// @param tradingModeArg            new trading mode; null = unchanged
    /// @param minQtyArg                 new minimum quantity; null = unchanged
    /// @param maxQtyArg                 new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg       new price-band flag; null = unchanged
    /// @param priceBandReferenceArg     new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg      new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg          new minimum display quantity; null = unchanged
    /// @param groupIdArg                new group assignment; null = unchanged
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price-basis override
    /// @param contractMultiplierArg     contract-multiplier override
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg,
                            final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg,
                            final @Nullable Long minDisplayQtyArg, final @Nullable String groupIdArg,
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
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg,
                priceBasisArg, contractMultiplierArg, FieldOverride.keep());
    }

    /// The update before T-0289: the price basis and contract multiplier are kept.
    ///
    /// @param tickSizeArg               new tick size; null = unchanged
    /// @param minPriceArg               new minimum price; null = unchanged
    /// @param maxPriceArg               new maximum price; null = unchanged
    /// @param lotSizeArg                new lot size; null = unchanged
    /// @param maxOrderSizeArg           new maximum order size; null = unchanged
    /// @param tradingModeArg            new trading mode; null = unchanged
    /// @param minQtyArg                 new minimum quantity; null = unchanged
    /// @param maxQtyArg                 new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg       new price-band flag; null = unchanged
    /// @param priceBandReferenceArg     new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg      new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg          new minimum display quantity; null = unchanged
    /// @param groupIdArg                new group assignment; null = unchanged
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg,
                            final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg,
                            final @Nullable Long minDisplayQtyArg, final @Nullable String groupIdArg,
                            final FieldOverride<String> tradingScheduleJsonArg,
                            final FieldOverride<Duration> rfqQuoteWindowArg,
                            final FieldOverride<Set<String>> rfqDealersArg,
                            final FieldOverride<String> priceBandJsonArg,
                            final FieldOverride<RiskLimitsConfig> riskLimitsArg,
                            final FieldOverride<Set<TradingMode>> sessionTypeEligibilityArg,
                            final FieldOverride<RfqWindowType> rfqQuoteWindowTypeArg,
                            final FieldOverride<Integer> rfqMinDealersArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg,
                FieldOverride.keep(), FieldOverride.keep());
    }

    /// Back-compatible constructor without the Feature 033 / T-0162
    /// per-instrument override fields (they default to `keep()`). Existing
    /// callers that only mutate the static instrument-config fields bind to
    /// this overload unchanged.
    ///
    /// @param tickSizeArg           new tick size; null = unchanged
    /// @param minPriceArg           new minimum price; null = unchanged
    /// @param maxPriceArg           new maximum price; null = unchanged
    /// @param lotSizeArg            new lot size; null = unchanged
    /// @param maxOrderSizeArg       new maximum order size; null = unchanged
    /// @param tradingModeArg        new trading mode; null = unchanged
    /// @param minQtyArg             new minimum quantity; null = unchanged
    /// @param maxQtyArg             new maximum quantity; null = unchanged
    /// @param priceBandEnabledArg   new price-band flag; null = unchanged
    /// @param priceBandReferenceArg new price-band reference; null = unchanged
    /// @param priceBandWidthBpsArg  new price-band width in bps; null = unchanged
    /// @param minDisplayQtyArg      new minimum display quantity; null = unchanged
    /// @param groupIdArg            new group assignment; null = unchanged
    public InstrumentUpdate(final @Nullable Long tickSizeArg, final @Nullable Long minPriceArg,
                            final @Nullable Long maxPriceArg, final @Nullable Long lotSizeArg,
                            final @Nullable Long maxOrderSizeArg, final @Nullable TradingMode tradingModeArg,
                            final @Nullable Long minQtyArg, final @Nullable Long maxQtyArg,
                            final @Nullable Boolean priceBandEnabledArg,
                            final @Nullable String priceBandReferenceArg,
                            final @Nullable Integer priceBandWidthBpsArg,
                            final @Nullable Long minDisplayQtyArg, final @Nullable String groupIdArg) {
        this(tickSizeArg, minPriceArg, maxPriceArg, lotSizeArg, maxOrderSizeArg, tradingModeArg,
                minQtyArg, maxQtyArg, priceBandEnabledArg, priceBandReferenceArg, priceBandWidthBpsArg,
                minDisplayQtyArg, groupIdArg,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep());
    }

    /// Returns true if every field is unchanged — i.e. the update is a no-op.
    ///
    /// @return `true` when no static field and no override field would change
    public boolean isEmpty() {
        return keepsStaticFields() && keepsTradingOverrides() && keepsRfqOverrides();
    }

    private boolean keepsStaticFields() {
        return tickSize == null && minPrice == null && maxPrice == null
                && lotSize == null && maxOrderSize == null && tradingMode == null
                && minQty == null && maxQty == null && priceBandEnabled == null
                && priceBandReference == null && priceBandWidthBps == null
                && minDisplayQty == null && groupId == null;
    }

    private boolean keepsTradingOverrides() {
        return tradingScheduleJson.isKeep()
                && priceBandJson.isKeep()
                && riskLimits.isKeep()
                && sessionTypeEligibility.isKeep()
                && priceBasis.isKeep()
                && contractMultiplier.isKeep()
                && reference.isKeep();
    }

    private boolean keepsRfqOverrides() {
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
