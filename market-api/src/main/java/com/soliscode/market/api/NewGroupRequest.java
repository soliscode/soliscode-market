/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// Request DTO for `InstrumentGroupService.createGroup(...)`.
///
/// All group-level fields are nullable; null means "no override at the
/// group tier" and resolution falls through to the venue default for
/// instruments assigned to this group.
///
/// @param groupId               unique non-blank group identifier
/// @param name                  operator-readable group name
/// @param tradingScheduleJson   optional schedule override (opaque JSON)
/// @param rfqQuoteWindow        optional RFQ quote-window override
/// @param rfqDealers            optional RFQ dealer allow-list
/// @param priceBandJson         optional price-band override (opaque JSON)
/// @param riskLimits            optional risk-limit overrides
/// @param sessionTypeEligibility optional session-type eligibility
/// @param rfqQuoteWindowType    optional RFQ window-type override (T-0161)
/// @param rfqMinDealers         optional MIN_DEALER threshold override (T-0161)
/// @param priceBasis            optional price basis for the notional (T-0289)
/// @param contractMultiplier    optional contract multiplier for the notional (T-0289)
/// @param rfqQuotePresentation  optional RFQ quote presentation, LIVE or SEALED (T-0303)
/// @param rfqDealersPerRequestMin optional fewest dealer firms an RFQ must reach (T-0311)
/// @param rfqDealersPerRequestMax optional most dealer firms an RFQ may name (T-0311)
/// @param rfqDisclosure         optional RFQ disclosure model (T-0313)
/// @param rfqAnonymousMinDealers optional fewest dealer firms an anonymous RFQ must reach (T-0313)
/// @param rfqDealerFeedback      optional RFQ dealer-feedback level (T-0314)
/// @param rfqShowSizeToDealers optional whether RFQ invitations carry the size (T-0312)
/// @param rfqMinQuoteSize optional smallest size an RFQ quote may state and an acceptance take (T-0358)
/// @param rfqQuoteLife optional whether an RFQ quote may stay good after quoting closes (T-0361)
public record NewGroupRequest(
        String groupId,
        String name,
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

    /// The request before T-0361: no quote life.
    ///
    /// @param groupIdArg unique non-blank group identifier
    /// @param nameArg operator-readable group name
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg optional price basis for the notional (T-0289)
    /// @param contractMultiplierArg optional contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg optional RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg optional RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg optional fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg optional RFQ dealer-feedback level (T-0314)
    /// @param rfqShowSizeToDealersArg optional whether RFQ invitations carry the size (T-0312)
    /// @param rfqMinQuoteSizeArg optional smallest size an RFQ quote may state and an acceptance take (T-0358)
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg, final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                           final @Nullable Integer rfqMinDealersArg, final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqDisclosureArg,
                           final @Nullable Integer rfqAnonymousMinDealersArg,
                           final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                           final @Nullable Boolean rfqShowSizeToDealersArg,
                           final @Nullable Long rfqMinQuoteSizeArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, null);
    }

    /// The request before T-0358: no minimum quote size.
    ///
    /// @param groupIdArg unique non-blank group identifier
    /// @param nameArg operator-readable group name
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg optional price basis for the notional (T-0289)
    /// @param contractMultiplierArg optional contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg optional RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg optional RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg optional fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg optional RFQ dealer-feedback level (T-0314)
    /// @param rfqShowSizeToDealersArg optional whether RFQ invitations carry the size (T-0312)
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg, final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                           final @Nullable Integer rfqMinDealersArg, final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqDisclosureArg,
                           final @Nullable Integer rfqAnonymousMinDealersArg,
                           final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                           final @Nullable Boolean rfqShowSizeToDealersArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, null);
    }

    /// The request before T-0312: no size-disclosure setting.
    ///
    /// @param groupIdArg unique non-blank group identifier
    /// @param nameArg operator-readable group name
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg optional price basis for the notional (T-0289)
    /// @param contractMultiplierArg optional contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg optional RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg optional RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg optional fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg optional RFQ dealer-feedback level (T-0314)
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg, final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                           final @Nullable Integer rfqMinDealersArg, final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqDisclosureArg,
                           final @Nullable Integer rfqAnonymousMinDealersArg,
                           final @Nullable RfqDealerFeedback rfqDealerFeedbackArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg, null);
    }

    /// The request before T-0314: no dealer-feedback level.
    ///
    /// @param groupIdArg unique non-blank group identifier
    /// @param nameArg operator-readable group name
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override (T-0161)
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override (T-0161)
    /// @param priceBasisArg optional price basis for the notional (T-0289)
    /// @param contractMultiplierArg optional contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg optional RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg optional RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg optional fewest dealer firms an anonymous RFQ must reach (T-0313)
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg, final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg, final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                           final @Nullable Integer rfqMinDealersArg, final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqDisclosureArg,
                           final @Nullable Integer rfqAnonymousMinDealersArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, null);
    }

    /// The request before T-0313: no disclosure model or anonymous minimum.
    ///
    /// @param groupIdArg               group identifier
    /// @param nameArg                  group name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    /// @param priceBasisArg            price basis
    /// @param contractMultiplierArg    contract multiplier
    /// @param rfqQuotePresentationArg  RFQ quote presentation
    /// @param rfqDealersPerRequestMinArg dealers-per-request minimum
    /// @param rfqDealersPerRequestMaxArg dealers-per-request maximum
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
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
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, null, null);
    }

    /// The request before T-0311: no dealers-per-request bounds.
    ///
    /// @param groupIdArg               group identifier
    /// @param nameArg                  group name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    /// @param priceBasisArg            price basis
    /// @param contractMultiplierArg    contract multiplier
    /// @param rfqQuotePresentationArg  RFQ quote presentation
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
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
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, null, null);
    }

    /// The request before T-0303: no RFQ quote presentation.
    ///
    /// @param groupIdArg               group identifier
    /// @param nameArg                  group name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    /// @param priceBasisArg            price basis
    /// @param contractMultiplierArg    contract multiplier
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                           final @Nullable Integer rfqMinDealersArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, null);
    }

    /// The request before T-0289: no price basis or contract multiplier.
    ///
    /// @param groupIdArg               group identifier
    /// @param nameArg                  group name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param rfqQuoteWindowTypeArg    RFQ window-type override
    /// @param rfqMinDealersArg         MIN_DEALER threshold override
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                           final @Nullable Integer rfqMinDealersArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, null, null);
    }

    /// Back-compatible constructor without the T-0161 RFQ window-type /
    /// min-dealers fields (they default to absent).
    ///
    /// @param groupIdArg               group identifier
    /// @param nameArg                  group name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    public NewGroupRequest(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, null, null, null, null);
    }
}
