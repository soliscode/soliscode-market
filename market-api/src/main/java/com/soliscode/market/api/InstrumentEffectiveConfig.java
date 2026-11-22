/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
/// @param rfqQuoteWindowType       resolved RFQ quote-window type
///                                 (TIMER / FIRST_RESPONSE)
/// @param rfqMinDealers            resolved minimum dealer count required
/// @param priceBasis               resolved price basis for the notional (T-0289); PER_UNIT by default
/// @param contractMultiplier       resolved contract multiplier for the notional (T-0289); 1 by default
/// @param rfqQuotePresentation     resolved RFQ quote presentation (T-0303); LIVE by default
/// @param rfqDealersPerRequestMin  resolved fewest dealer firms an RFQ must reach (T-0311); 1 by default
/// @param rfqDealersPerRequestMax  resolved most dealer firms an RFQ may name (T-0311); by default
///                                 `market.rfq.max-dealers`
/// @param rfqDisclosure            resolved RFQ disclosure model (T-0313); ANONYMOUS by default
/// @param rfqAnonymousMinDealers   resolved fewest dealer firms an anonymous RFQ must reach (T-0313);
///                                 1 by default
/// @param rfqDealerFeedback        resolved RFQ dealer-feedback level (T-0314); TRADED_AWAY by default
/// @param rfqShowSizeToDealers resolved whether RFQ invitations carry the size (T-0312); true by default
/// @param rfqMinQuoteSize the resolved smallest size a quote may state and an acceptance take (T-0358);
///                        0, none, by default
/// @param rfqQuoteLife the resolved whether a quote may stay good after quoting closes (T-0361);
///                     PAST_CLOSE by default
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
        RfqWindowType rfqQuoteWindowType,
        int rfqMinDealers,
        PriceBasis priceBasis,
        long contractMultiplier,
        QuotePresentation rfqQuotePresentation,
        int rfqDealersPerRequestMin,
        int rfqDealersPerRequestMax,
        RfqDisclosure rfqDisclosure,
        int rfqAnonymousMinDealers,
        RfqDealerFeedback rfqDealerFeedback,
        boolean rfqShowSizeToDealers,
        long rfqMinQuoteSize,
        RfqQuoteLife rfqQuoteLife,
        Map<GroupableField<?>, ResolutionTier> sourceTier
) {

    /// The anonymous minimum of a config built without one (T-0313).
    public static final int DEFAULT_ANONYMOUS_MIN_DEALERS = 1;

    /// The dealers-per-request minimum of a config built without one (T-0311).
    public static final int DEFAULT_DEALERS_PER_REQUEST_MIN = 1;

    /// The dealers-per-request maximum of a config built without one (T-0311): the default of
    /// `market.rfq.max-dealers`.
    public static final int DEFAULT_DEALERS_PER_REQUEST_MAX = 64;

    /// The config before T-0361: a quote may stay good after quoting closes.
    ///
    /// @param instrumentIdArg the instrument this snapshot describes
    /// @param groupIdArg the group the instrument is assigned to
    /// @param tradingScheduleJsonArg resolved schedule (opaque JSON), or null
    /// @param rfqQuoteWindowArg resolved RFQ quote-window duration
    /// @param rfqDealersArg resolved RFQ dealer allow-list
    /// @param priceBandJsonArg resolved price-band config (opaque JSON)
    /// @param riskLimitsArg resolved risk-limit overrides
    /// @param sessionTypeEligibilityArg resolved session-type eligibility
    /// @param rfqQuoteWindowTypeArg resolved RFQ quote-window type
    /// @param rfqMinDealersArg resolved minimum dealer count required
    /// @param priceBasisArg resolved price basis for the notional (T-0289); PER_UNIT by default
    /// @param contractMultiplierArg resolved contract multiplier for the notional (T-0289); 1 by default
    /// @param rfqQuotePresentationArg resolved RFQ quote presentation (T-0303); LIVE by default
    /// @param rfqDealersPerRequestMinArg resolved fewest dealer firms an RFQ must reach (T-0311); 1 by default
    /// @param rfqDealersPerRequestMaxArg resolved most dealer firms an RFQ may name (T-0311); by default
    /// @param rfqDisclosureArg resolved RFQ disclosure model (T-0313); ANONYMOUS by default
    /// @param rfqAnonymousMinDealersArg resolved fewest dealer firms an anonymous RFQ must reach (T-0313);
    /// @param rfqDealerFeedbackArg resolved RFQ dealer-feedback level (T-0314); TRADED_AWAY by default
    /// @param rfqShowSizeToDealersArg resolved whether RFQ invitations carry the size (T-0312)
    /// @param rfqMinQuoteSizeArg the resolved smallest size a quote may state and an acceptance take (T-0358)
    /// @param sourceTierArg per-field origin metadata for
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg, final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg, final int rfqMinDealersArg,
                                     final PriceBasis priceBasisArg, final long contractMultiplierArg,
                                     final QuotePresentation rfqQuotePresentationArg,
                                     final int rfqDealersPerRequestMinArg, final int rfqDealersPerRequestMaxArg,
                                     final RfqDisclosure rfqDisclosureArg, final int rfqAnonymousMinDealersArg,
                                     final RfqDealerFeedback rfqDealerFeedbackArg,
                                     final boolean rfqShowSizeToDealersArg, final long rfqMinQuoteSizeArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, RfqQuoteLife.PAST_CLOSE, sourceTierArg);
    }

    /// The config before T-0358: no minimum quote size.
    ///
    /// @param instrumentIdArg the instrument this snapshot describes
    /// @param groupIdArg the group the instrument is assigned to
    /// @param tradingScheduleJsonArg resolved schedule (opaque JSON), or null
    /// @param rfqQuoteWindowArg resolved RFQ quote-window duration
    /// @param rfqDealersArg resolved RFQ dealer allow-list
    /// @param priceBandJsonArg resolved price-band config (opaque JSON)
    /// @param riskLimitsArg resolved risk-limit overrides
    /// @param sessionTypeEligibilityArg resolved session-type eligibility
    /// @param rfqQuoteWindowTypeArg resolved RFQ quote-window type
    /// @param rfqMinDealersArg resolved minimum dealer count required
    /// @param priceBasisArg resolved price basis for the notional (T-0289); PER_UNIT by default
    /// @param contractMultiplierArg resolved contract multiplier for the notional (T-0289); 1 by default
    /// @param rfqQuotePresentationArg resolved RFQ quote presentation (T-0303); LIVE by default
    /// @param rfqDealersPerRequestMinArg resolved fewest dealer firms an RFQ must reach (T-0311); 1 by default
    /// @param rfqDealersPerRequestMaxArg resolved most dealer firms an RFQ may name (T-0311); by default
    /// @param rfqDisclosureArg resolved RFQ disclosure model (T-0313); ANONYMOUS by default
    /// @param rfqAnonymousMinDealersArg resolved fewest dealer firms an anonymous RFQ must reach (T-0313);
    /// @param rfqDealerFeedbackArg resolved RFQ dealer-feedback level (T-0314); TRADED_AWAY by default
    /// @param rfqShowSizeToDealersArg resolved whether RFQ invitations carry the size (T-0312)
    /// @param sourceTierArg per-field origin metadata for
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg, final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg, final int rfqMinDealersArg,
                                     final PriceBasis priceBasisArg, final long contractMultiplierArg,
                                     final QuotePresentation rfqQuotePresentationArg,
                                     final int rfqDealersPerRequestMinArg, final int rfqDealersPerRequestMaxArg,
                                     final RfqDisclosure rfqDisclosureArg, final int rfqAnonymousMinDealersArg,
                                     final RfqDealerFeedback rfqDealerFeedbackArg,
                                     final boolean rfqShowSizeToDealersArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, 0L, sourceTierArg);
    }

    /// The config before T-0312: invitations carry the size.
    ///
    /// @param instrumentIdArg the instrument this snapshot describes
    /// @param groupIdArg the group the instrument is assigned to
    /// @param tradingScheduleJsonArg resolved schedule (opaque JSON), or null
    /// @param rfqQuoteWindowArg resolved RFQ quote-window duration
    /// @param rfqDealersArg resolved RFQ dealer allow-list
    /// @param priceBandJsonArg resolved price-band config (opaque JSON)
    /// @param riskLimitsArg resolved risk-limit overrides
    /// @param sessionTypeEligibilityArg resolved session-type eligibility
    /// @param rfqQuoteWindowTypeArg resolved RFQ quote-window type
    /// @param rfqMinDealersArg resolved minimum dealer count required
    /// @param priceBasisArg resolved price basis for the notional (T-0289); PER_UNIT by default
    /// @param contractMultiplierArg resolved contract multiplier for the notional (T-0289); 1 by default
    /// @param rfqQuotePresentationArg resolved RFQ quote presentation (T-0303); LIVE by default
    /// @param rfqDealersPerRequestMinArg resolved fewest dealer firms an RFQ must reach (T-0311); 1 by default
    /// @param rfqDealersPerRequestMaxArg resolved most dealer firms an RFQ may name (T-0311); by default
    /// @param rfqDisclosureArg resolved RFQ disclosure model (T-0313); ANONYMOUS by default
    /// @param rfqAnonymousMinDealersArg resolved fewest dealer firms an anonymous RFQ must reach (T-0313);
    /// @param rfqDealerFeedbackArg resolved RFQ dealer-feedback level (T-0314); TRADED_AWAY by default
    /// @param sourceTierArg per-field origin metadata for
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg, final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg, final int rfqMinDealersArg,
                                     final PriceBasis priceBasisArg, final long contractMultiplierArg,
                                     final QuotePresentation rfqQuotePresentationArg,
                                     final int rfqDealersPerRequestMinArg, final int rfqDealersPerRequestMaxArg,
                                     final RfqDisclosure rfqDisclosureArg, final int rfqAnonymousMinDealersArg,
                                     final RfqDealerFeedback rfqDealerFeedbackArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg, true,
                sourceTierArg);
    }

    /// The config before T-0314: the dealer-feedback level is TRADED_AWAY.
    ///
    /// @param instrumentIdArg the instrument this snapshot describes
    /// @param groupIdArg the group the instrument is assigned to
    /// @param tradingScheduleJsonArg resolved schedule (opaque JSON), or null
    /// @param rfqQuoteWindowArg resolved RFQ quote-window duration
    /// @param rfqDealersArg resolved RFQ dealer allow-list
    /// @param priceBandJsonArg resolved price-band config (opaque JSON)
    /// @param riskLimitsArg resolved risk-limit overrides
    /// @param sessionTypeEligibilityArg resolved session-type eligibility
    /// @param rfqQuoteWindowTypeArg resolved RFQ quote-window type
    /// @param rfqMinDealersArg resolved minimum dealer count required
    /// @param priceBasisArg resolved price basis for the notional (T-0289); PER_UNIT by default
    /// @param contractMultiplierArg resolved contract multiplier for the notional (T-0289); 1 by default
    /// @param rfqQuotePresentationArg resolved RFQ quote presentation (T-0303); LIVE by default
    /// @param rfqDealersPerRequestMinArg resolved fewest dealer firms an RFQ must reach (T-0311); 1 by default
    /// @param rfqDealersPerRequestMaxArg resolved most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg resolved RFQ disclosure model (T-0313); ANONYMOUS by default
    /// @param rfqAnonymousMinDealersArg resolved fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param sourceTierArg per-field origin metadata
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg, final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg, final int rfqMinDealersArg,
                                     final PriceBasis priceBasisArg, final long contractMultiplierArg,
                                     final QuotePresentation rfqQuotePresentationArg,
                                     final int rfqDealersPerRequestMinArg, final int rfqDealersPerRequestMaxArg,
                                     final RfqDisclosure rfqDisclosureArg, final int rfqAnonymousMinDealersArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg,
                RfqDealerFeedback.TRADED_AWAY, sourceTierArg);
    }

    /// The config before T-0313: the disclosure model is ANONYMOUS and the anonymous minimum 1.
    ///
    /// @param instrumentIdArg          instrument id
    /// @param groupIdArg               group id
    /// @param tradingScheduleJsonArg   resolved schedule
    /// @param rfqQuoteWindowArg        resolved RFQ window duration
    /// @param rfqDealersArg            resolved RFQ dealers
    /// @param priceBandJsonArg         resolved price band
    /// @param riskLimitsArg            resolved risk limits
    /// @param sessionTypeEligibilityArg resolved session eligibility
    /// @param rfqQuoteWindowTypeArg    resolved RFQ window type
    /// @param rfqMinDealersArg         resolved MIN_DEALER threshold
    /// @param priceBasisArg            resolved price basis
    /// @param contractMultiplierArg    resolved contract multiplier
    /// @param rfqQuotePresentationArg  resolved RFQ quote presentation
    /// @param rfqDealersPerRequestMinArg resolved dealers-per-request minimum
    /// @param rfqDealersPerRequestMaxArg resolved dealers-per-request maximum
    /// @param sourceTierArg            per-field origin metadata
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg,
                                     final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg,
                                     final int rfqMinDealersArg,
                                     final PriceBasis priceBasisArg,
                                     final long contractMultiplierArg,
                                     final QuotePresentation rfqQuotePresentationArg,
                                     final int rfqDealersPerRequestMinArg,
                                     final int rfqDealersPerRequestMaxArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, priceBasisArg, contractMultiplierArg, rfqQuotePresentationArg,
                rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg, RfqDisclosure.ANONYMOUS,
                DEFAULT_ANONYMOUS_MIN_DEALERS, sourceTierArg);
    }

    /// The config before T-0311: the dealers-per-request bounds are 1 and 64.
    ///
    /// @param instrumentIdArg          instrument id
    /// @param groupIdArg               group id
    /// @param tradingScheduleJsonArg   resolved schedule
    /// @param rfqQuoteWindowArg        resolved RFQ window duration
    /// @param rfqDealersArg            resolved RFQ dealers
    /// @param priceBandJsonArg         resolved price band
    /// @param riskLimitsArg            resolved risk limits
    /// @param sessionTypeEligibilityArg resolved session eligibility
    /// @param rfqQuoteWindowTypeArg    resolved RFQ window type
    /// @param rfqMinDealersArg         resolved MIN_DEALER threshold
    /// @param priceBasisArg            resolved price basis
    /// @param contractMultiplierArg    resolved contract multiplier
    /// @param rfqQuotePresentationArg  resolved RFQ quote presentation
    /// @param sourceTierArg            per-field origin metadata
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg,
                                     final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg,
                                     final int rfqMinDealersArg,
                                     final PriceBasis priceBasisArg,
                                     final long contractMultiplierArg,
                                     final QuotePresentation rfqQuotePresentationArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, priceBasisArg, contractMultiplierArg, rfqQuotePresentationArg,
                DEFAULT_DEALERS_PER_REQUEST_MIN, DEFAULT_DEALERS_PER_REQUEST_MAX, sourceTierArg);
    }

    /// The config before T-0303: quotes are presented LIVE.
    ///
    /// @param instrumentIdArg          instrument id
    /// @param groupIdArg               group id
    /// @param tradingScheduleJsonArg   resolved schedule
    /// @param rfqQuoteWindowArg        resolved RFQ window duration
    /// @param rfqDealersArg            resolved RFQ dealers
    /// @param priceBandJsonArg         resolved price band
    /// @param riskLimitsArg            resolved risk limits
    /// @param sessionTypeEligibilityArg resolved session eligibility
    /// @param rfqQuoteWindowTypeArg    resolved RFQ window type
    /// @param rfqMinDealersArg         resolved MIN_DEALER threshold
    /// @param priceBasisArg            resolved price basis
    /// @param contractMultiplierArg    resolved contract multiplier
    /// @param sourceTierArg            per-field origin metadata
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg,
                                     final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg,
                                     final int rfqMinDealersArg,
                                     final PriceBasis priceBasisArg,
                                     final long contractMultiplierArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, priceBasisArg, contractMultiplierArg, QuotePresentation.LIVE, sourceTierArg);
    }

    /// The config before T-0289: the price basis is PER_UNIT and the multiplier 1.
    ///
    /// @param instrumentIdArg          instrument id
    /// @param groupIdArg               group id
    /// @param tradingScheduleJsonArg   resolved schedule
    /// @param rfqQuoteWindowArg        resolved RFQ window duration
    /// @param rfqDealersArg            resolved RFQ dealers
    /// @param priceBandJsonArg         resolved price band
    /// @param riskLimitsArg            resolved risk limits
    /// @param sessionTypeEligibilityArg resolved session eligibility
    /// @param rfqQuoteWindowTypeArg    resolved RFQ window type
    /// @param rfqMinDealersArg         resolved MIN_DEALER threshold
    /// @param sourceTierArg            per-field origin metadata
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg,
                                     final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final RfqWindowType rfqQuoteWindowTypeArg,
                                     final int rfqMinDealersArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, PriceBasis.PER_UNIT, 1L, QuotePresentation.LIVE, sourceTierArg);
    }

    /// Back-compatible constructor without the T-0161 RFQ window-type /
    /// min-dealers fields (default TIMER / 1).
    ///
    /// @param instrumentIdArg          instrument id
    /// @param groupIdArg               group id
    /// @param tradingScheduleJsonArg   resolved schedule
    /// @param rfqQuoteWindowArg        resolved RFQ window duration
    /// @param rfqDealersArg            resolved RFQ dealers
    /// @param priceBandJsonArg         resolved price band
    /// @param riskLimitsArg            resolved risk limits
    /// @param sessionTypeEligibilityArg resolved session eligibility
    /// @param sourceTierArg            per-field origin metadata
    public InstrumentEffectiveConfig(final int instrumentIdArg, final String groupIdArg,
                                     final @Nullable String tradingScheduleJsonArg,
                                     final Duration rfqQuoteWindowArg,
                                     final Set<String> rfqDealersArg,
                                     final @Nullable String priceBandJsonArg,
                                     final RiskLimitsConfig riskLimitsArg,
                                     final Set<TradingMode> sessionTypeEligibilityArg,
                                     final Map<GroupableField<?>, ResolutionTier> sourceTierArg) {
        this(instrumentIdArg, groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg,
                RfqWindowType.TIMER, 1, PriceBasis.PER_UNIT, 1L, QuotePresentation.LIVE, sourceTierArg);
    }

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
        if (field == GroupableField.PRICE_BAND_JSON) {
            return (T) priceBandJson;
        }
        if (field == GroupableField.RISK_LIMITS) {
            return (T) riskLimits;
        }
        if (field == GroupableField.SESSION_TYPE_ELIGIBILITY) {
            return (T) sessionTypeEligibility;
        }
        if (field == GroupableField.PRICE_BASIS) {
            return (T) priceBasis;
        }
        if (field == GroupableField.CONTRACT_MULTIPLIER) {
            return (T) Long.valueOf(contractMultiplier);
        }
        return rfqValue(field);
    }

    @SuppressWarnings("unchecked")
    private <T> @Nullable T rfqValue(final GroupableField<T> field) {
        if (field == GroupableField.RFQ_QUOTE_WINDOW) {
            return (T) rfqQuoteWindow;
        }
        if (field == GroupableField.RFQ_DEALERS) {
            return (T) rfqDealers;
        }
        if (field == GroupableField.RFQ_QUOTE_WINDOW_TYPE) {
            return (T) rfqQuoteWindowType;
        }
        if (field == GroupableField.RFQ_MIN_DEALERS) {
            return (T) Integer.valueOf(rfqMinDealers);
        }
        if (field == GroupableField.RFQ_QUOTE_PRESENTATION) {
            return (T) rfqQuotePresentation;
        }
        if (field == GroupableField.RFQ_DEALERS_PER_REQUEST_MIN) {
            return (T) Integer.valueOf(rfqDealersPerRequestMin);
        }
        if (field == GroupableField.RFQ_DEALERS_PER_REQUEST_MAX) {
            return (T) Integer.valueOf(rfqDealersPerRequestMax);
        }
        return rfqDealerValue(field);
    }

    @SuppressWarnings("unchecked")
    private <T> @Nullable T rfqDealerValue(final GroupableField<T> field) {
        if (field == GroupableField.RFQ_DISCLOSURE) {
            return (T) rfqDisclosure;
        }
        if (field == GroupableField.RFQ_ANONYMOUS_MIN_DEALERS) {
            return (T) Integer.valueOf(rfqAnonymousMinDealers);
        }
        if (field == GroupableField.RFQ_DEALER_FEEDBACK) {
            return (T) rfqDealerFeedback;
        }
        if (field == GroupableField.RFQ_SHOW_SIZE_TO_DEALERS) {
            return (T) Boolean.valueOf(rfqShowSizeToDealers);
        }
        if (field == GroupableField.RFQ_MIN_QUOTE_SIZE) {
            return (T) Long.valueOf(rfqMinQuoteSize);
        }
        if (field == GroupableField.RFQ_QUOTE_LIFE) {
            return (T) rfqQuoteLife;
        }
        throw new IllegalArgumentException("unknown GroupableField: " + field);
    }
}
