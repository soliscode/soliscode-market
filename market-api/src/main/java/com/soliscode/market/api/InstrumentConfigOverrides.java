/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Per-instrument (Tier 1) effective-config overrides carried on the
/// [Instrument] entity (Feature 033 / T-0162).
///
/// Each field mirrors a group-able field on [InstrumentGroup] / the
/// venue tier. A non-null value here is the instrument-level override that
/// wins over the assigned group and the venue default in
/// `InstrumentEffectiveConfigResolver`; `null` means "no instrument-level
/// override — fall through to the group → venue tiers."
///
/// These overrides are runtime-mutable through `UPDATE_INSTRUMENT`
/// ([InstrumentUpdate]): the post-state `Instrument` (carrying the updated
/// overrides) is broadcast as the command's `ENTITY_JSON` payload, so the
/// change propagates cross-process and triggers
/// `resolver.rebuildForInstrument(...)` on every node.
///
/// @param tradingScheduleJson    instrument-level trading-schedule override
/// @param rfqQuoteWindow         instrument-level RFQ quote-window override
/// @param rfqDealers             instrument-level RFQ dealer allow-list override
/// @param priceBandJson          instrument-level price-band override
/// @param riskLimits             instrument-level risk-limit override
/// @param sessionTypeEligibility instrument-level session-type eligibility override
/// @param rfqQuoteWindowType     instrument-level RFQ window-type override (T-0161 field set)
/// @param rfqMinDealers          instrument-level MIN_DEALER threshold override (T-0161 field set)
/// @param priceBasis             instrument-level price basis for the notional (T-0289)
/// @param contractMultiplier     instrument-level contract multiplier for the notional (T-0289)
/// @param rfqQuotePresentation   instrument-level RFQ quote presentation, LIVE or SEALED (T-0303)
/// @param rfqDealersPerRequestMin instrument-level fewest dealer firms an RFQ must reach (T-0311)
/// @param rfqDealersPerRequestMax instrument-level most dealer firms an RFQ may name (T-0311)
/// @param rfqDisclosure          instrument-level RFQ disclosure model (T-0313)
/// @param rfqAnonymousMinDealers instrument-level fewest dealer firms an anonymous RFQ must reach (T-0313)
/// @param rfqDealerFeedback      instrument-level RFQ dealer-feedback level (T-0314)
/// @param rfqShowSizeToDealers instrument-level whether RFQ invitations carry the size (T-0312)
/// @param rfqMinQuoteSize instrument-level smallest size an RFQ quote may state and an acceptance take (T-0358)
/// @param rfqQuoteLife instrument-level whether an RFQ quote may stay good after quoting closes (T-0361)
public record InstrumentConfigOverrides(
        @Nullable String tradingScheduleJson,
        @Nullable Duration rfqQuoteWindow,
        @Nullable Set<String> rfqDealers,
        @Nullable String priceBandJson,
        @Nullable RiskLimitsConfig riskLimits,
        @Nullable Set<TradingMode> sessionTypeEligibility,
        @Nullable RfqWindowType rfqQuoteWindowType,
        @Nullable Integer rfqMinDealers,
        @Nullable PriceBasis priceBasis,
        @Nullable Long contractMultiplier,
        @Nullable QuotePresentation rfqQuotePresentation,
        @Nullable Integer rfqDealersPerRequestMin,
        @Nullable Integer rfqDealersPerRequestMax,
        @Nullable RfqDisclosure rfqDisclosure,
        @Nullable Integer rfqAnonymousMinDealers,
        @Nullable RfqDealerFeedback rfqDealerFeedback,
        @Nullable Boolean rfqShowSizeToDealers,
        @Nullable Long rfqMinQuoteSize,
        @Nullable RfqQuoteLife rfqQuoteLife
) {

    /// The empty override set — every field `null` (no instrument-level
    /// override). The canonical "no overrides" value used for instruments
    /// created without per-instrument config and for back-compatible
    /// construction / deserialization.
    public static final InstrumentConfigOverrides NONE =
            new InstrumentConfigOverrides(null, null, null, null, null, null, null, null, null, null, null, null, null,
                    null, null);

    /// The override set before T-0361: no quote life.
    ///
    /// @param tradingScheduleJsonArg instrument-level trading-schedule override
    /// @param rfqQuoteWindowArg instrument-level RFQ quote-window override
    /// @param rfqDealersArg instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg instrument-level price-band override
    /// @param riskLimitsArg instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg instrument-level RFQ window-type override (T-0161 field set)
    /// @param rfqMinDealersArg instrument-level MIN_DEALER threshold override (T-0161 field set)
    /// @param priceBasisArg instrument-level price basis for the notional (T-0289)
    /// @param contractMultiplierArg instrument-level contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg instrument-level RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg instrument-level fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg instrument-level most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg instrument-level RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg instrument-level fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg instrument-level RFQ dealer-feedback level (T-0314)
    /// @param rfqShowSizeToDealersArg instrument-level whether RFQ invitations carry the size (T-0312)
    /// @param rfqMinQuoteSizeArg instrument-level smallest size an RFQ quote may state and an acceptance take (T-0358)
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg,
                                     final @Nullable PriceBasis priceBasisArg,
                                     final @Nullable Long contractMultiplierArg,
                                     final @Nullable QuotePresentation rfqQuotePresentationArg,
                                     final @Nullable Integer rfqDealersPerRequestMinArg,
                                     final @Nullable Integer rfqDealersPerRequestMaxArg,
                                     final @Nullable RfqDisclosure rfqDisclosureArg,
                                     final @Nullable Integer rfqAnonymousMinDealersArg,
                                     final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                                     final @Nullable Boolean rfqShowSizeToDealersArg,
                                     final @Nullable Long rfqMinQuoteSizeArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, null);
    }

    /// The override set before T-0358: no minimum quote size.
    ///
    /// @param tradingScheduleJsonArg instrument-level trading-schedule override
    /// @param rfqQuoteWindowArg instrument-level RFQ quote-window override
    /// @param rfqDealersArg instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg instrument-level price-band override
    /// @param riskLimitsArg instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg instrument-level RFQ window-type override (T-0161 field set)
    /// @param rfqMinDealersArg instrument-level MIN_DEALER threshold override (T-0161 field set)
    /// @param priceBasisArg instrument-level price basis for the notional (T-0289)
    /// @param contractMultiplierArg instrument-level contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg instrument-level RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg instrument-level fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg instrument-level most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg instrument-level RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg instrument-level fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg instrument-level RFQ dealer-feedback level (T-0314)
    /// @param rfqShowSizeToDealersArg instrument-level whether RFQ invitations carry the size (T-0312)
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg,
                                     final @Nullable PriceBasis priceBasisArg,
                                     final @Nullable Long contractMultiplierArg,
                                     final @Nullable QuotePresentation rfqQuotePresentationArg,
                                     final @Nullable Integer rfqDealersPerRequestMinArg,
                                     final @Nullable Integer rfqDealersPerRequestMaxArg,
                                     final @Nullable RfqDisclosure rfqDisclosureArg,
                                     final @Nullable Integer rfqAnonymousMinDealersArg,
                                     final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                                     final @Nullable Boolean rfqShowSizeToDealersArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, null);
    }

    /// The override set before T-0312: no size-disclosure setting.
    ///
    /// @param tradingScheduleJsonArg instrument-level trading-schedule override
    /// @param rfqQuoteWindowArg instrument-level RFQ quote-window override
    /// @param rfqDealersArg instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg instrument-level price-band override
    /// @param riskLimitsArg instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg instrument-level RFQ window-type override (T-0161 field set)
    /// @param rfqMinDealersArg instrument-level MIN_DEALER threshold override (T-0161 field set)
    /// @param priceBasisArg instrument-level price basis for the notional (T-0289)
    /// @param contractMultiplierArg instrument-level contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg instrument-level RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg instrument-level fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg instrument-level most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg instrument-level RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg instrument-level fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg instrument-level RFQ dealer-feedback level (T-0314)
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg,
                                     final @Nullable PriceBasis priceBasisArg,
                                     final @Nullable Long contractMultiplierArg,
                                     final @Nullable QuotePresentation rfqQuotePresentationArg,
                                     final @Nullable Integer rfqDealersPerRequestMinArg,
                                     final @Nullable Integer rfqDealersPerRequestMaxArg,
                                     final @Nullable RfqDisclosure rfqDisclosureArg,
                                     final @Nullable Integer rfqAnonymousMinDealersArg,
                                     final @Nullable RfqDealerFeedback rfqDealerFeedbackArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg, null);
    }

    /// The override set before T-0314: no dealer-feedback level.
    ///
    /// @param tradingScheduleJsonArg instrument-level trading-schedule override
    /// @param rfqQuoteWindowArg instrument-level RFQ quote-window override
    /// @param rfqDealersArg instrument-level RFQ dealer allow-list override
    /// @param priceBandJsonArg instrument-level price-band override
    /// @param riskLimitsArg instrument-level risk-limit override
    /// @param sessionTypeEligibilityArg instrument-level session-type eligibility override
    /// @param rfqQuoteWindowTypeArg instrument-level RFQ window-type override (T-0161 field set)
    /// @param rfqMinDealersArg instrument-level MIN_DEALER threshold override (T-0161 field set)
    /// @param priceBasisArg instrument-level price basis for the notional (T-0289)
    /// @param contractMultiplierArg instrument-level contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg instrument-level RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg instrument-level fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg instrument-level most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg instrument-level RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg instrument-level fewest dealer firms an anonymous RFQ must reach (T-0313)
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg,
                                     final @Nullable PriceBasis priceBasisArg,
                                     final @Nullable Long contractMultiplierArg,
                                     final @Nullable QuotePresentation rfqQuotePresentationArg,
                                     final @Nullable Integer rfqDealersPerRequestMinArg,
                                     final @Nullable Integer rfqDealersPerRequestMaxArg,
                                     final @Nullable RfqDisclosure rfqDisclosureArg,
                                     final @Nullable Integer rfqAnonymousMinDealersArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, null);
    }

    /// The override set before T-0313: no disclosure model or anonymous minimum.
    ///
    /// @param tradingScheduleJsonArg    trading-schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price basis override
    /// @param contractMultiplierArg     contract multiplier override
    /// @param rfqQuotePresentationArg   RFQ quote presentation override
    /// @param rfqDealersPerRequestMinArg dealers-per-request minimum override
    /// @param rfqDealersPerRequestMaxArg dealers-per-request maximum override
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg,
                                     final @Nullable PriceBasis priceBasisArg,
                                     final @Nullable Long contractMultiplierArg,
                                     final @Nullable QuotePresentation rfqQuotePresentationArg,
                                     final @Nullable Integer rfqDealersPerRequestMinArg,
                                     final @Nullable Integer rfqDealersPerRequestMaxArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, null, null);
    }

    /// The override set before T-0311: no dealers-per-request bounds.
    ///
    /// @param tradingScheduleJsonArg    trading-schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price basis override
    /// @param contractMultiplierArg     contract multiplier override
    /// @param rfqQuotePresentationArg   RFQ quote presentation override
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg,
                                     final @Nullable PriceBasis priceBasisArg,
                                     final @Nullable Long contractMultiplierArg,
                                     final @Nullable QuotePresentation rfqQuotePresentationArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, null, null);
    }

    /// The override set before T-0303: no RFQ quote presentation.
    ///
    /// @param tradingScheduleJsonArg    trading-schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price basis override
    /// @param contractMultiplierArg     contract multiplier override
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg,
                                     final @Nullable PriceBasis priceBasisArg,
                                     final @Nullable Long contractMultiplierArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, null);
    }

    /// The override set before T-0289: no price basis or contract multiplier.
    ///
    /// @param tradingScheduleJsonArg    trading-schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit override
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    public InstrumentConfigOverrides(final @Nullable String tradingScheduleJsonArg,
                                     final @Nullable Duration rfqQuoteWindowArg,
                                     final @Nullable Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final @Nullable RiskLimitsConfig riskLimitsArg,
                                     final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                     final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                     final @Nullable Integer rfqMinDealersArg) {
        this(tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg, riskLimitsArg,
                sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, null, null, null);
    }

    /// Returns true if every field is `null` — i.e. there is no
    /// instrument-level override at any group-able field.
    ///
    /// @return `true` when this carries no overrides
    public boolean isEmpty() {
        return hasNoTradingOverrides() && hasNoRfqOverrides();
    }

    private boolean hasNoTradingOverrides() {
        return tradingScheduleJson == null
                && priceBandJson == null
                && riskLimits == null
                && sessionTypeEligibility == null
                && priceBasis == null
                && contractMultiplier == null;
    }

    private boolean hasNoRfqOverrides() {
        return rfqQuoteWindow == null
                && rfqDealers == null
                && rfqQuoteWindowType == null
                && rfqMinDealers == null
                && rfqQuotePresentation == null
                && rfqDealersPerRequestMin == null
                && rfqDealersPerRequestMax == null
                && rfqDisclosure == null
                && rfqAnonymousMinDealers == null
                && rfqDealerFeedback == null
                && rfqShowSizeToDealers == null
                && rfqMinQuoteSize == null
                && rfqQuoteLife == null;
    }
}
