/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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
/// - `rfqQuoteWindow` — optional RFQ quote-window duration override.
/// - `rfqDealers` — optional RFQ dealer allow-list (CompId set).
/// - `priceBandJson` — optional price-band parameters as JSON.
/// - `riskLimits` — optional risk-limit overrides; sub-schema owned by
///   F-018 (currently a placeholder).
/// - `sessionTypeEligibility` — optional eligibility filter
///   (`ORDER`, `RFQ`, `BOTH`).
/// - `rfqQuoteWindowType` — optional RFQ quote-window close strategy
///   override (T-0161, Feature 039).
/// - `rfqMinDealers` — optional `MIN_DEALER` threshold override (T-0161).
/// - `rfqDealersPerRequestMin`, `rfqDealersPerRequestMax` — optional bounds on the dealer firms
///   an RFQ reaches and names (T-0311).
/// - `rfqDisclosure`, `rfqAnonymousMinDealers` — optional disclosure model and the fewest dealer
///   firms an anonymous RFQ must reach (T-0313).
/// - `rfqDealerFeedback` — optional level of what losing dealers learn (T-0314).
/// - `createdAtNanos` — wall-clock nanos of creation (0 for YAML seed).
/// - `updatedAtNanos` — wall-clock nanos of the most recent mutation.
///
/// @param groupId               stable group identifier (non-blank)
/// @param name                  operator-readable group name (non-blank)
/// @param tradingScheduleJson   optional schedule override (opaque JSON)
/// @param rfqQuoteWindow        optional RFQ quote-window duration override
/// @param rfqDealers            optional RFQ dealer allow-list
/// @param priceBandJson         optional price-band override (opaque JSON)
/// @param riskLimits            optional risk-limit overrides
/// @param sessionTypeEligibility optional session-type eligibility
/// @param rfqQuoteWindowType    optional RFQ window-type override
/// @param rfqMinDealers         optional MIN_DEALER threshold override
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
        @Nullable RfqQuoteLife rfqQuoteLife,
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

    /// The group before T-0361: no quote life.
    ///
    /// @param groupIdArg stable group identifier (non-blank)
    /// @param nameArg operator-readable group name (non-blank)
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window duration override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override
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
    /// @param createdAtNanosArg wall-clock nanos of creation
    /// @param updatedAtNanosArg wall-clock nanos of the most recent mutation
    public InstrumentGroup(final String groupIdArg, final String nameArg,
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
                           final @Nullable Long rfqMinQuoteSizeArg, final long createdAtNanosArg,
                           final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, null, createdAtNanosArg, updatedAtNanosArg);
    }

    /// The group before T-0358: no minimum quote size.
    ///
    /// @param groupIdArg stable group identifier (non-blank)
    /// @param nameArg operator-readable group name (non-blank)
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window duration override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override
    /// @param priceBasisArg optional price basis for the notional (T-0289)
    /// @param contractMultiplierArg optional contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg optional RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg optional RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg optional fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg optional RFQ dealer-feedback level (T-0314)
    /// @param rfqShowSizeToDealersArg optional whether RFQ invitations carry the size (T-0312)
    /// @param createdAtNanosArg wall-clock nanos of creation
    /// @param updatedAtNanosArg wall-clock nanos of the most recent mutation
    public InstrumentGroup(final String groupIdArg, final String nameArg,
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
                           final @Nullable Boolean rfqShowSizeToDealersArg, final long createdAtNanosArg,
                           final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, null, createdAtNanosArg, updatedAtNanosArg);
    }

    /// The group before T-0312: no size-disclosure setting.
    ///
    /// @param groupIdArg stable group identifier (non-blank)
    /// @param nameArg operator-readable group name (non-blank)
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window duration override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override
    /// @param priceBasisArg optional price basis for the notional (T-0289)
    /// @param contractMultiplierArg optional contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg optional RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg optional RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg optional fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param rfqDealerFeedbackArg optional RFQ dealer-feedback level (T-0314)
    /// @param createdAtNanosArg wall-clock nanos of creation
    /// @param updatedAtNanosArg wall-clock nanos of the most recent mutation
    public InstrumentGroup(final String groupIdArg, final String nameArg,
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
                           final @Nullable RfqDealerFeedback rfqDealerFeedbackArg, final long createdAtNanosArg,
                           final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg, null,
                createdAtNanosArg, updatedAtNanosArg);
    }

    /// The group before T-0314: no dealer-feedback level.
    ///
    /// @param groupIdArg stable group identifier (non-blank)
    /// @param nameArg operator-readable group name (non-blank)
    /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
    /// @param rfqQuoteWindowArg optional RFQ quote-window duration override
    /// @param rfqDealersArg optional RFQ dealer allow-list
    /// @param priceBandJsonArg optional price-band override (opaque JSON)
    /// @param riskLimitsArg optional risk-limit overrides
    /// @param sessionTypeEligibilityArg optional session-type eligibility
    /// @param rfqQuoteWindowTypeArg optional RFQ window-type override
    /// @param rfqMinDealersArg optional MIN_DEALER threshold override
    /// @param priceBasisArg optional price basis for the notional (T-0289)
    /// @param contractMultiplierArg optional contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentationArg optional RFQ quote presentation, LIVE or SEALED (T-0303)
    /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ must reach (T-0311)
    /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ may name (T-0311)
    /// @param rfqDisclosureArg optional RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealersArg optional fewest dealer firms an anonymous RFQ must reach (T-0313)
    /// @param createdAtNanosArg wall-clock nanos of creation
    /// @param updatedAtNanosArg wall-clock nanos of the most recent mutation
    public InstrumentGroup(final String groupIdArg, final String nameArg,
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
                           final @Nullable Integer rfqAnonymousMinDealersArg, final long createdAtNanosArg,
                           final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, null, createdAtNanosArg,
                updatedAtNanosArg);
    }

    /// The group before T-0313: no disclosure model or anonymous minimum.
    ///
    /// @param groupIdArg                group id
    /// @param nameArg                   operator-readable name
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price basis override
    /// @param contractMultiplierArg     contract multiplier override
    /// @param rfqQuotePresentationArg   RFQ quote presentation override
    /// @param rfqDealersPerRequestMinArg dealers-per-request minimum override
    /// @param rfqDealersPerRequestMaxArg dealers-per-request maximum override
    /// @param createdAtNanosArg         creation nanos
    /// @param updatedAtNanosArg         last-update nanos
    public InstrumentGroup(final String groupIdArg, final String nameArg,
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
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final long createdAtNanosArg, final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, priceBasisArg, contractMultiplierArg, rfqQuotePresentationArg,
                rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg, null, null,
                createdAtNanosArg, updatedAtNanosArg);
    }

    /// The group before T-0311: no dealers-per-request bounds.
    ///
    /// @param groupIdArg                group id
    /// @param nameArg                   operator-readable name
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price basis override
    /// @param contractMultiplierArg     contract multiplier override
    /// @param rfqQuotePresentationArg   RFQ quote presentation override
    /// @param createdAtNanosArg         creation nanos
    /// @param updatedAtNanosArg         last-update nanos
    public InstrumentGroup(final String groupIdArg, final String nameArg,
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
                           final long createdAtNanosArg, final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, priceBasisArg, contractMultiplierArg, rfqQuotePresentationArg, null, null,
                createdAtNanosArg, updatedAtNanosArg);
    }

    /// The group before T-0303: no RFQ quote presentation.
    ///
    /// @param groupIdArg                group id
    /// @param nameArg                   operator-readable name
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param priceBasisArg             price basis override
    /// @param contractMultiplierArg     contract multiplier override
    /// @param createdAtNanosArg         creation nanos
    /// @param updatedAtNanosArg         last-update nanos
    public InstrumentGroup(final String groupIdArg, final String nameArg,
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
                           final long createdAtNanosArg, final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, priceBasisArg, contractMultiplierArg, null, createdAtNanosArg, updatedAtNanosArg);
    }

    /// The group before T-0289: no price basis or contract multiplier.
    ///
    /// @param groupIdArg                group id
    /// @param nameArg                   operator-readable name
    /// @param tradingScheduleJsonArg    schedule override
    /// @param rfqQuoteWindowArg         RFQ quote-window override
    /// @param rfqDealersArg             RFQ dealer allow-list override
    /// @param priceBandJsonArg          price-band override
    /// @param riskLimitsArg             risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility override
    /// @param rfqQuoteWindowTypeArg     RFQ window-type override
    /// @param rfqMinDealersArg          MIN_DEALER threshold override
    /// @param createdAtNanosArg         creation nanos
    /// @param updatedAtNanosArg         last-update nanos
    public InstrumentGroup(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                           final @Nullable Integer rfqMinDealersArg,
                           final long createdAtNanosArg, final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg,
                rfqMinDealersArg, null, null, null, createdAtNanosArg, updatedAtNanosArg);
    }

    /// Back-compatible constructor without the T-0161 RFQ window-type /
    /// min-dealers fields (they default to absent). Preserves the pre-T-0161
    /// construction sites.
    ///
    /// @param groupIdArg               stable group identifier
    /// @param nameArg                  group name
    /// @param tradingScheduleJsonArg   schedule override
    /// @param rfqQuoteWindowArg        RFQ quote-window duration override
    /// @param rfqDealersArg            RFQ dealer allow-list
    /// @param priceBandJsonArg         price-band override
    /// @param riskLimitsArg            risk-limit overrides
    /// @param sessionTypeEligibilityArg session-type eligibility
    /// @param createdAtNanosArg        creation nanos
    /// @param updatedAtNanosArg        last-mutation nanos
    public InstrumentGroup(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsConfig riskLimitsArg,
                           final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                           final long createdAtNanosArg, final long updatedAtNanosArg) {
        this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, null, null, null, null, null,
                createdAtNanosArg, updatedAtNanosArg);
    }

    /// Returns a copy with the given trading-schedule JSON; null clears the
    /// override.
    ///
    /// @param json           new schedule override, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the schedule override applied
    public InstrumentGroup withTradingScheduleJson(final @Nullable String json, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, json, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ quote window; null clears the override.
    ///
    /// @param window         new RFQ quote-window duration, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the RFQ quote-window override applied
    public InstrumentGroup withRfqQuoteWindow(final @Nullable Duration window, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, window, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ dealer allow-list; null clears the override.
    ///
    /// @param dealers        new RFQ dealer allow-list, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the RFQ dealer allow-list override applied
    public InstrumentGroup withRfqDealers(final @Nullable Set<String> dealers, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, dealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ window-type; null clears the override.
    ///
    /// @param type           new RFQ window-type, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the RFQ window-type override applied
    public InstrumentGroup withRfqQuoteWindowType(final @Nullable RfqWindowType type, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                type, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given MIN_DEALER threshold; null clears the override.
    ///
    /// @param minDealers     new MIN_DEALER threshold, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the MIN_DEALER threshold override applied
    public InstrumentGroup withRfqMinDealers(final @Nullable Integer minDealers, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, minDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given price basis; null clears the override (T-0289).
    ///
    /// @param basis          new price basis, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the price-basis override applied
    public InstrumentGroup withPriceBasis(final @Nullable PriceBasis basis, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, basis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given contract multiplier; null clears the override (T-0289).
    ///
    /// @param multiplier     new contract multiplier, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the contract-multiplier override applied
    public InstrumentGroup withContractMultiplier(final @Nullable Long multiplier, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, multiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ quote presentation; null clears the override (T-0303).
    ///
    /// @param presentation   LIVE or SEALED, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the presentation override applied
    public InstrumentGroup withRfqQuotePresentation(final @Nullable QuotePresentation presentation,
                                                    final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, presentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given dealers-per-request minimum; null clears the override (T-0311).
    ///
    /// @param min            the fewest dealer firms an RFQ must reach, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the minimum override applied
    public InstrumentGroup withRfqDealersPerRequestMin(final @Nullable Integer min, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                min, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers, rfqDealerFeedback,
                rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given dealers-per-request maximum; null clears the override (T-0311).
    ///
    /// @param max            the most dealer firms an RFQ may name, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the maximum override applied
    public InstrumentGroup withRfqDealersPerRequestMax(final @Nullable Integer max, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, max, rfqDisclosure, rfqAnonymousMinDealers, rfqDealerFeedback,
                rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ disclosure model; null clears the override (T-0313).
    ///
    /// @param disclosure     FULL_DISCLOSURE, ANONYMOUS or POST_TRADE, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the disclosure-model override applied
    public InstrumentGroup withRfqDisclosure(final @Nullable RfqDisclosure disclosure, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, disclosure, rfqAnonymousMinDealers, rfqDealerFeedback,
                rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given anonymous minimum; null clears the override (T-0313).
    ///
    /// @param min            the fewest dealer firms an anonymous RFQ must reach, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the anonymous-minimum override applied
    public InstrumentGroup withRfqAnonymousMinDealers(final @Nullable Integer min, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, min, rfqDealerFeedback,
                rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ dealer-feedback level; null clears the override (T-0314).
    ///
    /// @param feedback       NONE, TRADED_AWAY, COVER or BEST, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the dealer-feedback override applied
    public InstrumentGroup withRfqDealerFeedback(final @Nullable RfqDealerFeedback feedback,
                                                 final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers, feedback,
                rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife,
                createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given price-band JSON; null clears the override.
    ///
    /// @param json           new price-band override, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the price-band override applied
    public InstrumentGroup withPriceBandJson(final @Nullable String json, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                json, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given risk limits; null clears the override.
    ///
    /// @param limits         new risk-limit overrides, or null to clear them
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the risk-limit override applied
    public InstrumentGroup withRiskLimits(final @Nullable RiskLimitsConfig limits, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, limits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given session-type eligibility; null clears the override.
    ///
    /// @param eligibility    new session-type eligibility, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the session-type eligibility override applied
    public InstrumentGroup withSessionTypeEligibility(final @Nullable Set<TradingMode> eligibility,
                                                       final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, eligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given name.
    ///
    /// @param newName        new operator-readable name (non-blank)
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the updated name
    public InstrumentGroup withName(final String newName, final long timestampNanos) {
        Objects.requireNonNull(newName, "name");
        if (newName.isBlank()) {
            throw new IllegalArgumentException("name must not be blank");
        }
        return new InstrumentGroup(groupId, newName, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ size-disclosure setting; null clears the override (T-0312).
    ///
    /// @param showSize       whether RFQ invitations carry the size, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the size-disclosure override applied
    public InstrumentGroup withRfqShowSizeToDealers(final @Nullable Boolean showSize, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, showSize, rfqMinQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ minimum quote size; null clears the override (T-0358).
    ///
    /// @param minQuoteSize   the smallest size a quote may state and an acceptance take, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the minimum-quote-size override applied
    public InstrumentGroup withRfqMinQuoteSize(final @Nullable Long minQuoteSize, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, minQuoteSize, rfqQuoteLife, createdAtNanos, timestampNanos);
    }

    /// Returns a copy with the given RFQ quote life; null clears the override (T-0361).
    ///
    /// @param quoteLife      whether a quote may stay good after quoting closes, or null to clear it
    /// @param timestampNanos wall-clock nanos to stamp as the update time
    /// @return a new group with the quote-life override applied
    public InstrumentGroup withRfqQuoteLife(final @Nullable RfqQuoteLife quoteLife, final long timestampNanos) {
        return new InstrumentGroup(groupId, name, tradingScheduleJson, rfqQuoteWindow, rfqDealers,
                priceBandJson, riskLimits, sessionTypeEligibility,
                rfqQuoteWindowType, rfqMinDealers, priceBasis, contractMultiplier, rfqQuotePresentation,
                rfqDealersPerRequestMin, rfqDealersPerRequestMax, rfqDisclosure, rfqAnonymousMinDealers,
                rfqDealerFeedback, rfqShowSizeToDealers, rfqMinQuoteSize, quoteLife, createdAtNanos, timestampNanos);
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
