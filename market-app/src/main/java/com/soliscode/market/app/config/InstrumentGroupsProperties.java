/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;

/// `market.instrument-groups.*` — Feature 033 instrument-groups
/// configuration block (T-0145 — formerly the
/// `MarketProperties.InstrumentGroups` nested record).
///
/// Defines the venue-wide group catalog and the assignment between
/// instruments and groups. The implicit `DEFAULT` group is
/// auto-materialized at startup; YAML may declare `DEFAULT` explicitly
/// (a WARN fires if its values diverge from venue defaults — see
/// `MarketConfigValidator`).
///
/// @param defaultGroupId       implicit-DEFAULT group id (default `"DEFAULT"`)
/// @param propagationTimeoutMs wait bound on `CompletableFuture` returned
///                             from create/update/delete (default 5000ms)
/// @param groups               YAML-declared group catalog
@ConfigurationProperties(prefix = "market.instrument-groups")
public record InstrumentGroupsProperties(
        @Nullable String defaultGroupId,
        @Nullable Long propagationTimeoutMs,
        @Nullable List<GroupConfig> groups
) {

    /// Canonical constructor — Spring Boot's `@ConstructorBinding` is
    /// required. Per the auto-memory note `feedback_record_constructor_binding.md`,
    /// any properties record with multiple constructors silently binds
    /// nested fields to null without it.
    @ConstructorBinding
    public InstrumentGroupsProperties {}

    /// Returns the effective default group id with the implicit fallback applied.
    ///
    /// @return the configured default group id, or `DEFAULT` when unset
    public String defaultGroupIdOrDefault() {
        return defaultGroupId != null ? defaultGroupId : "DEFAULT";
    }

    /// Returns the effective propagation timeout with the implicit fallback applied.
    ///
    /// @return the configured propagation timeout in ms, or 5000 when unset
    public long propagationTimeoutMsOrDefault() {
        return propagationTimeoutMs != null ? propagationTimeoutMs : 5000L;
    }

    /// Per-group YAML record — mirrors the closed group-able field set on
    /// `com.soliscode.market.api.InstrumentGroup`. All fields are nullable
    /// at the YAML tier; null means "no override at the group tier" and
    /// `InstrumentEffectiveConfigResolver` resolves through to the venue
    /// default for instruments assigned to this group.
    ///
    /// @param groupId               group identifier (non-blank, alnum + `_` + `-`)
    /// @param name                  operator-readable group name
    /// @param tradingScheduleJson   optional schedule override (opaque JSON)
    /// @param rfqQuoteWindow        optional RFQ quote-window override
    /// @param rfqDealers            optional RFQ dealer allow-list (CompId set)
    /// @param priceBandJson         optional price-band override (opaque JSON)
    /// @param riskLimits            optional risk-limit overrides
    /// @param sessionTypeEligibility optional session-type eligibility filter
    /// @param priceBasis            optional price basis of the group's instruments, for their notional
    ///                              (T-0289): `PER_UNIT` or `PERCENT_OF_PAR`; absent = the venue default
    ///                              `PER_UNIT`
    /// @param contractMultiplier    optional contract multiplier of the group's instruments, 1 or more
    ///                              (T-0289); absent = 1
    /// @param rfqQuotePresentation  optional RFQ quote presentation of the group's instruments, `LIVE` or
    ///                              `SEALED` (T-0303); absent = the venue's `market.rfq.quote-presentation`
    /// @param rfqDealersPerRequestMin optional fewest dealer firms an RFQ on the group's instruments must
    ///                              reach, 1 or more (T-0311); absent = `market.rfq.dealers-per-request.min`
    /// @param rfqDealersPerRequestMax optional most dealer firms an RFQ on the group's instruments may name
    ///                              (T-0311); absent = `market.rfq.dealers-per-request.max`
    /// @param rfqAnonymizationStrategy optional disclosure model of RFQs on the group's instruments
    ///                              (T-0313): `FULL_DISCLOSURE`, `ANONYMOUS` or `POST_TRADE`; absent =
    ///                              `market.rfq.anonymization.strategy`
    /// @param rfqAnonymizationMinDealers optional fewest dealer firms an anonymous RFQ on the group's
    ///                              instruments must reach, from 1 to `market.rfq.max-dealers` (T-0313);
    ///                              absent = `market.rfq.anonymization.min-dealers`
    /// @param rfqDealerFeedback     optional level of what the losing dealers of RFQs on the group's
    ///                              instruments learn (T-0314): `NONE`, `TRADED_AWAY`, `COVER` or `BEST`;
    ///                              absent = `market.rfq.dealer-feedback`
    /// @param rfqShowSizeToDealers  optional whether the RFQ invitations of the group's instruments carry
    ///                              the size (T-0312); absent = `market.rfq.show-size-to-dealers`
    /// @param rfqMinQuoteSize       optional smallest size a quote on the group's instruments may state and
    ///                              an acceptance take (T-0358), 0 or more; absent =
    ///                              `market.rfq.min-quote-size`
    /// @param rfqQuoteLife          optional whether a quote on the group's instruments may stay good after
    ///                              quoting closes (T-0361); absent = `market.rfq.quote-life`
    public record GroupConfig(
            String groupId,
            String name,
            @Nullable String tradingScheduleJson,
            @Nullable Duration rfqQuoteWindow,
            @Nullable Set<String> rfqDealers,
            @Nullable String priceBandJson,
            @Nullable RiskLimitsYaml riskLimits,
            @Nullable Set<String> sessionTypeEligibility,
            @Nullable PriceBasis priceBasis,
            @Nullable Long contractMultiplier,
            @Nullable QuotePresentation rfqQuotePresentation,
            @Nullable Integer rfqDealersPerRequestMin,
            @Nullable Integer rfqDealersPerRequestMax,
            @Nullable RfqDisclosure rfqAnonymizationStrategy,
            @Nullable Integer rfqAnonymizationMinDealers,
            @Nullable RfqDealerFeedback rfqDealerFeedback,
            @Nullable Boolean rfqShowSizeToDealers,
            @Nullable Long rfqMinQuoteSize,
            @Nullable RfqQuoteLife rfqQuoteLife
    ) {

        /// Canonical constructor: `@ConstructorBinding` is required because the record declares a
        /// convenience constructor; without it Spring binds nothing.
        @ConstructorBinding
        public GroupConfig { }

        /// The group before T-0361: no quote life.
        ///
        /// @param groupIdArg group identifier (non-blank, alnum + `_` + `-`)
        /// @param nameArg operator-readable group name
        /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
        /// @param rfqQuoteWindowArg optional RFQ quote-window override
        /// @param rfqDealersArg optional RFQ dealer allow-list (CompId set)
        /// @param priceBandJsonArg optional price-band override (opaque JSON)
        /// @param riskLimitsArg optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        /// @param priceBasisArg optional price basis of the group's instruments, for their notional
        /// @param contractMultiplierArg optional contract multiplier of the group's instruments, 1 or more
        /// @param rfqQuotePresentationArg optional RFQ quote presentation of the group's instruments, `LIVE` or
        /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ on the group's instruments must
        /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ on the group's instruments may name
        /// @param rfqAnonymizationStrategyArg optional disclosure model of RFQs on the group's instruments
        /// @param rfqAnonymizationMinDealersArg optional fewest dealer firms an anonymous RFQ on the group's
        /// @param rfqDealerFeedbackArg optional level of what the losing dealers of RFQs on the group's
        /// @param rfqShowSizeToDealersArg optional whether the RFQ invitations of the group's instruments carry
        /// @param rfqMinQuoteSizeArg optional smallest size a quote on the group's instruments may state
        public GroupConfig(final String groupIdArg,
                           final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqAnonymizationStrategyArg,
                           final @Nullable Integer rfqAnonymizationMinDealersArg,
                           final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                           final @Nullable Boolean rfqShowSizeToDealersArg,
                           final @Nullable Long rfqMinQuoteSizeArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, priceBasisArg, contractMultiplierArg,
                    rfqQuotePresentationArg, rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg,
                    rfqAnonymizationStrategyArg, rfqAnonymizationMinDealersArg, rfqDealerFeedbackArg,
                    rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, null);
        }

        /// The group before T-0358: no minimum quote size.
        ///
        /// @param groupIdArg group identifier (non-blank, alnum + `_` + `-`)
        /// @param nameArg operator-readable group name
        /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
        /// @param rfqQuoteWindowArg optional RFQ quote-window override
        /// @param rfqDealersArg optional RFQ dealer allow-list (CompId set)
        /// @param priceBandJsonArg optional price-band override (opaque JSON)
        /// @param riskLimitsArg optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        /// @param priceBasisArg optional price basis of the group's instruments, for their notional
        /// @param contractMultiplierArg optional contract multiplier of the group's instruments, 1 or more
        /// @param rfqQuotePresentationArg optional RFQ quote presentation of the group's instruments, `LIVE` or
        /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ on the group's instruments must
        /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ on the group's instruments may name
        /// @param rfqAnonymizationStrategyArg optional disclosure model of RFQs on the group's instruments
        /// @param rfqAnonymizationMinDealersArg optional fewest dealer firms an anonymous RFQ on the group's
        /// @param rfqDealerFeedbackArg optional level of what the losing dealers of RFQs on the group's
        /// @param rfqShowSizeToDealersArg optional whether the RFQ invitations of the group's instruments carry
        public GroupConfig(final String groupIdArg,
                           final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqAnonymizationStrategyArg,
                           final @Nullable Integer rfqAnonymizationMinDealersArg,
                           final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                           final @Nullable Boolean rfqShowSizeToDealersArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, priceBasisArg, contractMultiplierArg,
                    rfqQuotePresentationArg, rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg,
                    rfqAnonymizationStrategyArg, rfqAnonymizationMinDealersArg, rfqDealerFeedbackArg,
                    rfqShowSizeToDealersArg, null);
        }

        /// The group before T-0312: no size-disclosure setting.
        ///
        /// @param groupIdArg group identifier (non-blank, alnum + `_` + `-`)
        /// @param nameArg operator-readable group name
        /// @param tradingScheduleJsonArg optional schedule override (opaque JSON)
        /// @param rfqQuoteWindowArg optional RFQ quote-window override
        /// @param rfqDealersArg optional RFQ dealer allow-list (CompId set)
        /// @param priceBandJsonArg optional price-band override (opaque JSON)
        /// @param riskLimitsArg optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        /// @param priceBasisArg optional price basis of the group's instruments, for their notional
        /// @param contractMultiplierArg optional contract multiplier of the group's instruments, 1 or more
        /// @param rfqQuotePresentationArg optional RFQ quote presentation of the group's instruments, `LIVE` or
        /// @param rfqDealersPerRequestMinArg optional fewest dealer firms an RFQ on the group's instruments must
        /// @param rfqDealersPerRequestMaxArg optional most dealer firms an RFQ on the group's instruments may name
        /// @param rfqAnonymizationStrategyArg optional disclosure model of RFQs on the group's instruments
        /// @param rfqAnonymizationMinDealersArg optional fewest dealer firms an anonymous RFQ on the group's
        /// @param rfqDealerFeedbackArg optional level of what the losing dealers of RFQs on the group's
        public GroupConfig(final String groupIdArg,
                           final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqAnonymizationStrategyArg,
                           final @Nullable Integer rfqAnonymizationMinDealersArg,
                           final @Nullable RfqDealerFeedback rfqDealerFeedbackArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, priceBasisArg, contractMultiplierArg,
                    rfqQuotePresentationArg, rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg,
                    rfqAnonymizationStrategyArg, rfqAnonymizationMinDealersArg, rfqDealerFeedbackArg, null);
        }

        /// The group before T-0314: no dealer-feedback level.
        ///
        /// @param groupIdArg                group identifier
        /// @param nameArg                   operator-readable group name
        /// @param tradingScheduleJsonArg    optional schedule override
        /// @param rfqQuoteWindowArg         optional RFQ quote-window override
        /// @param rfqDealersArg             optional RFQ dealer allow-list
        /// @param priceBandJsonArg          optional price-band override
        /// @param riskLimitsArg             optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        /// @param priceBasisArg             optional price basis
        /// @param contractMultiplierArg     optional contract multiplier
        /// @param rfqQuotePresentationArg   optional RFQ quote presentation
        /// @param rfqDealersPerRequestMinArg optional dealers-per-request minimum
        /// @param rfqDealersPerRequestMaxArg optional dealers-per-request maximum
        /// @param rfqAnonymizationStrategyArg optional disclosure model
        /// @param rfqAnonymizationMinDealersArg optional anonymous minimum
        public GroupConfig(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg,
                           final @Nullable RfqDisclosure rfqAnonymizationStrategyArg,
                           final @Nullable Integer rfqAnonymizationMinDealersArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, priceBasisArg, contractMultiplierArg,
                    rfqQuotePresentationArg, rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg,
                    rfqAnonymizationStrategyArg, rfqAnonymizationMinDealersArg, null);
        }

        /// The group before T-0313: no disclosure model or anonymous minimum.
        ///
        /// @param groupIdArg                group identifier
        /// @param nameArg                   operator-readable group name
        /// @param tradingScheduleJsonArg    optional schedule override
        /// @param rfqQuoteWindowArg         optional RFQ quote-window override
        /// @param rfqDealersArg             optional RFQ dealer allow-list
        /// @param priceBandJsonArg          optional price-band override
        /// @param riskLimitsArg             optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        /// @param priceBasisArg             optional price basis
        /// @param contractMultiplierArg     optional contract multiplier
        /// @param rfqQuotePresentationArg   optional RFQ quote presentation
        /// @param rfqDealersPerRequestMinArg optional dealers-per-request minimum
        /// @param rfqDealersPerRequestMaxArg optional dealers-per-request maximum
        public GroupConfig(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg,
                           final @Nullable Integer rfqDealersPerRequestMinArg,
                           final @Nullable Integer rfqDealersPerRequestMaxArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, priceBasisArg, contractMultiplierArg,
                    rfqQuotePresentationArg, rfqDealersPerRequestMinArg, rfqDealersPerRequestMaxArg, null, null);
        }

        /// The group before T-0311: no dealers-per-request bounds.
        ///
        /// @param groupIdArg                group identifier
        /// @param nameArg                   operator-readable group name
        /// @param tradingScheduleJsonArg    optional schedule override
        /// @param rfqQuoteWindowArg         optional RFQ quote-window override
        /// @param rfqDealersArg             optional RFQ dealer allow-list
        /// @param priceBandJsonArg          optional price-band override
        /// @param riskLimitsArg             optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        /// @param priceBasisArg             optional price basis
        /// @param contractMultiplierArg     optional contract multiplier
        /// @param rfqQuotePresentationArg   optional RFQ quote presentation
        public GroupConfig(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg,
                           final @Nullable QuotePresentation rfqQuotePresentationArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, priceBasisArg, contractMultiplierArg,
                    rfqQuotePresentationArg, null, null);
        }

        /// The group before T-0303: no RFQ quote presentation.
        ///
        /// @param groupIdArg                group identifier
        /// @param nameArg                   operator-readable group name
        /// @param tradingScheduleJsonArg    optional schedule override
        /// @param rfqQuoteWindowArg         optional RFQ quote-window override
        /// @param rfqDealersArg             optional RFQ dealer allow-list
        /// @param priceBandJsonArg          optional price-band override
        /// @param riskLimitsArg             optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        /// @param priceBasisArg             optional price basis
        /// @param contractMultiplierArg     optional contract multiplier
        public GroupConfig(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg,
                           final @Nullable PriceBasis priceBasisArg,
                           final @Nullable Long contractMultiplierArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, priceBasisArg, contractMultiplierArg, null);
        }

        /// The group before T-0289: no price basis or contract multiplier.
        ///
        /// @param groupIdArg                group identifier
        /// @param nameArg                   operator-readable group name
        /// @param tradingScheduleJsonArg    optional schedule override
        /// @param rfqQuoteWindowArg         optional RFQ quote-window override
        /// @param rfqDealersArg             optional RFQ dealer allow-list
        /// @param priceBandJsonArg          optional price-band override
        /// @param riskLimitsArg             optional risk-limit overrides
        /// @param sessionTypeEligibilityArg optional session-type eligibility filter
        public GroupConfig(final String groupIdArg, final String nameArg,
                           final @Nullable String tradingScheduleJsonArg,
                           final @Nullable Duration rfqQuoteWindowArg,
                           final @Nullable Set<String> rfqDealersArg,
                           final @Nullable String priceBandJsonArg,
                           final @Nullable RiskLimitsYaml riskLimitsArg,
                           final @Nullable Set<String> sessionTypeEligibilityArg) {
            this(groupIdArg, nameArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, null, null);
        }
    }

    /// YAML view of `com.soliscode.market.api.RiskLimitsConfig`. v1
    /// placeholder shape — F-018 owns the schema.
    ///
    /// @param maxOrderNotional optional cap on a single order's notional value
    /// @param maxDailyNotional optional cap on cumulative daily notional
    /// @param maxOrderRate     optional cap on order rate (orders per second)
    public record RiskLimitsYaml(
            @Nullable Long maxOrderNotional,
            @Nullable Long maxDailyNotional,
            @Nullable Integer maxOrderRate
    ) {}
}
