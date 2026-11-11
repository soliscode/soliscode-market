package com.soliscode.market.refdata;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.EffectiveConfigLookup;
import com.soliscode.market.api.GroupableField;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentConfigOverrides;
import com.soliscode.market.api.InstrumentEffectiveConfig;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupCatalog;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.QuotePresentation;
import com.soliscode.market.api.ResolutionTier;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;

/// Three-tier (instrument → group → venue) effective-config resolver
/// with per-instrument cached snapshots.
///
/// Hot-path readers (`effective(int)` / `effectiveValue(int, GroupableField<T>)`)
/// perform exactly one `ConcurrentHashMap.get` and one record-field
/// access — lock-free, allocation-free, and safe under concurrent
/// rebuild because `ConcurrentHashMap.put` provides the necessary
/// release/acquire semantics. Readers see either the pre-rebuild or
/// post-rebuild `InstrumentEffectiveConfig` instance, never a torn one.
///
/// Rebuild runs on the consumer's command-drain thread (single-threaded
/// per process) when (a) the instrument's group assignment changes,
/// (b) the assigned group's config changes, or (c) a venue default
/// flips. Rebuild fires
/// [`EffectiveConfigChangeListener`][EffectiveConfigChangeListener] for
/// each field whose resolved value changed.
///
/// **Wiring contract.** This class does not subscribe to upstream events
/// itself; the wiring class (typically a `@Configuration` in `market-app`)
/// is responsible for invoking
/// `rebuildForInstrument` / `rebuildForGroup` / `rebuildAll` from the
/// appropriate listeners on `InstrumentService`,
/// `InstrumentGroupService`, and `SystemConfigService`.
///
/// **Inputs.** The resolver pulls inputs from three pluggable lookups:
/// (i) `instrumentLookup` — the per-instrument override values keyed by
/// instrument id, (ii) `groupCatalog` — the registered groups, and
/// (iii) `venueDefaults` — the venue-tier baseline values. Each lookup
/// is a small functional interface so the resolver can be unit-tested
/// without pulling in `InstrumentService` or `SystemConfigService`.
public final class InstrumentEffectiveConfigResolver implements EffectiveConfigLookup {

    /// Per-instrument override lookup. The resolver calls this on every
    /// rebuild to pull tier-1 values; null returned for any field means
    /// "no instrument-level override at this tier."
    public interface InstrumentOverridesLookup {
        /// Returns the per-instrument overrides for the given instrument,
        /// or null if the instrument is unknown.
        ///
        /// @param instrumentId the instrument id
        /// @return the per-instrument overrides, or null if the instrument is unknown
        @Nullable InstrumentOverrides find(int instrumentId);
    }

    /// Per-instrument override values along with the assigned groupId.
    /// Each field is nullable; null means no instrument-level override.
    ///
    /// @param groupId               the assigned group id (non-null;
    ///                              `"DEFAULT"` for unassigned)
    /// @param tradingScheduleJson   instrument-level schedule override
    /// @param rfqQuoteWindow        instrument-level RFQ window override
    /// @param rfqDealers            instrument-level RFQ dealer override
    /// @param priceBandJson         instrument-level price-band override
    /// @param riskLimits            instrument-level risk-limit override
    /// @param sessionTypeEligibility instrument-level eligibility override
    /// @param rfqQuoteWindowType    instrument-level RFQ window-type override (T-0162)
    /// @param rfqMinDealers         instrument-level MIN_DEALER threshold override (T-0162)
    /// @param priceBasis            instrument-level price basis for the notional (T-0289)
    /// @param contractMultiplier    instrument-level contract multiplier for the notional (T-0289)
    /// @param rfqQuotePresentation  instrument-level RFQ quote presentation (T-0303)
    /// @param rfqDealersPerRequestMin instrument-level dealers-per-request minimum (T-0311)
    /// @param rfqDealersPerRequestMax instrument-level dealers-per-request maximum (T-0311)
    /// @param rfqDisclosure         instrument-level RFQ disclosure model (T-0313)
    /// @param rfqAnonymousMinDealers instrument-level anonymous minimum (T-0313)
    /// @param rfqDealerFeedback     instrument-level RFQ dealer-feedback level (T-0314)
    /// @param rfqShowSizeToDealers  instrument-level RFQ size disclosure (T-0312)
    /// @param rfqMinQuoteSize       instrument-level RFQ minimum quote size (T-0358)
    /// @param rfqQuoteLife          instrument-level RFQ quote life (T-0361)
    public record InstrumentOverrides(
            String groupId,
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

        /// The overrides before T-0361: no quote life.
        ///
        /// @param groupIdArg the assigned group id (non-null;
        /// @param tradingScheduleJsonArg instrument-level schedule override
        /// @param rfqQuoteWindowArg instrument-level RFQ window override
        /// @param rfqDealersArg instrument-level RFQ dealer override
        /// @param priceBandJsonArg instrument-level price-band override
        /// @param riskLimitsArg instrument-level risk-limit override
        /// @param sessionTypeEligibilityArg instrument-level eligibility override
        /// @param rfqQuoteWindowTypeArg instrument-level RFQ window-type override (T-0162)
        /// @param rfqMinDealersArg instrument-level MIN_DEALER threshold override (T-0162)
        /// @param priceBasisArg instrument-level price basis for the notional (T-0289)
        /// @param contractMultiplierArg instrument-level contract multiplier for the notional (T-0289)
        /// @param rfqQuotePresentationArg instrument-level RFQ quote presentation (T-0303)
        /// @param rfqDealersPerRequestMinArg instrument-level dealers-per-request minimum (T-0311)
        /// @param rfqDealersPerRequestMaxArg instrument-level dealers-per-request maximum (T-0311)
        /// @param rfqDisclosureArg instrument-level RFQ disclosure model (T-0313)
        /// @param rfqAnonymousMinDealersArg instrument-level anonymous minimum (T-0313)
        /// @param rfqDealerFeedbackArg instrument-level RFQ dealer-feedback level (T-0314)
        /// @param rfqShowSizeToDealersArg instrument-level RFQ size disclosure (T-0312)
        /// @param rfqMinQuoteSizeArg instrument-level RFQ minimum quote size (T-0358)
        public InstrumentOverrides(final String groupIdArg,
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
                                   final @Nullable RfqDisclosure rfqDisclosureArg,
                                   final @Nullable Integer rfqAnonymousMinDealersArg,
                                   final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                                   final @Nullable Boolean rfqShowSizeToDealersArg,
                                   final @Nullable Long rfqMinQuoteSizeArg) {
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, rfqMinQuoteSizeArg, null);
        }

        /// The overrides before T-0358: no minimum quote size.
        ///
        /// @param groupIdArg the assigned group id (non-null;
        /// @param tradingScheduleJsonArg instrument-level schedule override
        /// @param rfqQuoteWindowArg instrument-level RFQ window override
        /// @param rfqDealersArg instrument-level RFQ dealer override
        /// @param priceBandJsonArg instrument-level price-band override
        /// @param riskLimitsArg instrument-level risk-limit override
        /// @param sessionTypeEligibilityArg instrument-level eligibility override
        /// @param rfqQuoteWindowTypeArg instrument-level RFQ window-type override (T-0162)
        /// @param rfqMinDealersArg instrument-level MIN_DEALER threshold override (T-0162)
        /// @param priceBasisArg instrument-level price basis for the notional (T-0289)
        /// @param contractMultiplierArg instrument-level contract multiplier for the notional (T-0289)
        /// @param rfqQuotePresentationArg instrument-level RFQ quote presentation (T-0303)
        /// @param rfqDealersPerRequestMinArg instrument-level dealers-per-request minimum (T-0311)
        /// @param rfqDealersPerRequestMaxArg instrument-level dealers-per-request maximum (T-0311)
        /// @param rfqDisclosureArg instrument-level RFQ disclosure model (T-0313)
        /// @param rfqAnonymousMinDealersArg instrument-level anonymous minimum (T-0313)
        /// @param rfqDealerFeedbackArg instrument-level RFQ dealer-feedback level (T-0314)
        /// @param rfqShowSizeToDealersArg instrument-level RFQ size disclosure (T-0312)
        public InstrumentOverrides(final String groupIdArg,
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
                                   final @Nullable RfqDisclosure rfqDisclosureArg,
                                   final @Nullable Integer rfqAnonymousMinDealersArg,
                                   final @Nullable RfqDealerFeedback rfqDealerFeedbackArg,
                                   final @Nullable Boolean rfqShowSizeToDealersArg) {
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg,
                rfqShowSizeToDealersArg, null);
        }

        /// The overrides before T-0312: no size-disclosure setting.
        ///
        /// @param groupIdArg the assigned group id (non-null;
        /// @param tradingScheduleJsonArg instrument-level schedule override
        /// @param rfqQuoteWindowArg instrument-level RFQ window override
        /// @param rfqDealersArg instrument-level RFQ dealer override
        /// @param priceBandJsonArg instrument-level price-band override
        /// @param riskLimitsArg instrument-level risk-limit override
        /// @param sessionTypeEligibilityArg instrument-level eligibility override
        /// @param rfqQuoteWindowTypeArg instrument-level RFQ window-type override (T-0162)
        /// @param rfqMinDealersArg instrument-level MIN_DEALER threshold override (T-0162)
        /// @param priceBasisArg instrument-level price basis for the notional (T-0289)
        /// @param contractMultiplierArg instrument-level contract multiplier for the notional (T-0289)
        /// @param rfqQuotePresentationArg instrument-level RFQ quote presentation (T-0303)
        /// @param rfqDealersPerRequestMinArg instrument-level dealers-per-request minimum (T-0311)
        /// @param rfqDealersPerRequestMaxArg instrument-level dealers-per-request maximum (T-0311)
        /// @param rfqDisclosureArg instrument-level RFQ disclosure model (T-0313)
        /// @param rfqAnonymousMinDealersArg instrument-level anonymous minimum (T-0313)
        /// @param rfqDealerFeedbackArg instrument-level RFQ dealer-feedback level (T-0314)
        public InstrumentOverrides(final String groupIdArg,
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
                                   final @Nullable RfqDisclosure rfqDisclosureArg,
                                   final @Nullable Integer rfqAnonymousMinDealersArg,
                                   final @Nullable RfqDealerFeedback rfqDealerFeedbackArg) {
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, rfqDealerFeedbackArg, null);
        }

        /// The overrides before T-0314: no dealer-feedback level.
        ///
        /// @param groupIdArg                the assigned group id
        /// @param tradingScheduleJsonArg    schedule override
        /// @param rfqQuoteWindowArg         RFQ window override
        /// @param rfqDealersArg             RFQ dealer override
        /// @param priceBandJsonArg          price-band override
        /// @param riskLimitsArg             risk-limit override
        /// @param sessionTypeEligibilityArg eligibility override
        /// @param rfqQuoteWindowTypeArg     RFQ window-type override
        /// @param rfqMinDealersArg          MIN_DEALER threshold override
        /// @param priceBasisArg             price basis
        /// @param contractMultiplierArg     contract multiplier
        /// @param rfqQuotePresentationArg   RFQ quote presentation
        /// @param rfqDealersPerRequestMinArg dealers-per-request minimum
        /// @param rfqDealersPerRequestMaxArg dealers-per-request maximum
        /// @param rfqDisclosureArg          RFQ disclosure model
        /// @param rfqAnonymousMinDealersArg anonymous minimum
        public InstrumentOverrides(final String groupIdArg,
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
                                   final @Nullable RfqDisclosure rfqDisclosureArg,
                                   final @Nullable Integer rfqAnonymousMinDealersArg) {
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                    contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                    rfqDealersPerRequestMaxArg, rfqDisclosureArg, rfqAnonymousMinDealersArg, null);
        }

        /// The overrides before T-0313: no disclosure model or anonymous minimum.
        ///
        /// @param groupIdArg                the assigned group id
        /// @param tradingScheduleJsonArg    schedule override
        /// @param rfqQuoteWindowArg         RFQ window override
        /// @param rfqDealersArg             RFQ dealer override
        /// @param priceBandJsonArg          price-band override
        /// @param riskLimitsArg             risk-limit override
        /// @param sessionTypeEligibilityArg eligibility override
        /// @param rfqQuoteWindowTypeArg     RFQ window-type override
        /// @param rfqMinDealersArg          MIN_DEALER threshold override
        /// @param priceBasisArg             price basis
        /// @param contractMultiplierArg     contract multiplier
        /// @param rfqQuotePresentationArg   RFQ quote presentation
        /// @param rfqDealersPerRequestMinArg dealers-per-request minimum
        /// @param rfqDealersPerRequestMaxArg dealers-per-request maximum
        public InstrumentOverrides(final String groupIdArg,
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
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                    contractMultiplierArg, rfqQuotePresentationArg, rfqDealersPerRequestMinArg,
                    rfqDealersPerRequestMaxArg, null, null);
        }

        /// The overrides before T-0311: no dealers-per-request bounds.
        ///
        /// @param groupIdArg                the assigned group id
        /// @param tradingScheduleJsonArg    schedule override
        /// @param rfqQuoteWindowArg         RFQ window override
        /// @param rfqDealersArg             RFQ dealer override
        /// @param priceBandJsonArg          price-band override
        /// @param riskLimitsArg             risk-limit override
        /// @param sessionTypeEligibilityArg eligibility override
        /// @param rfqQuoteWindowTypeArg     RFQ window-type override
        /// @param rfqMinDealersArg          MIN_DEALER threshold override
        /// @param priceBasisArg             price basis
        /// @param contractMultiplierArg     contract multiplier
        /// @param rfqQuotePresentationArg   RFQ quote presentation
        public InstrumentOverrides(final String groupIdArg,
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
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                    contractMultiplierArg, rfqQuotePresentationArg, null, null);
        }

        /// The overrides before T-0303: no RFQ quote presentation.
        ///
        /// @param groupIdArg                the assigned group id
        /// @param tradingScheduleJsonArg    schedule override
        /// @param rfqQuoteWindowArg         RFQ window override
        /// @param rfqDealersArg             RFQ dealer override
        /// @param priceBandJsonArg          price-band override
        /// @param riskLimitsArg             risk-limit override
        /// @param sessionTypeEligibilityArg eligibility override
        /// @param rfqQuoteWindowTypeArg     RFQ window-type override
        /// @param rfqMinDealersArg          MIN_DEALER threshold override
        /// @param priceBasisArg             price basis
        /// @param contractMultiplierArg     contract multiplier
        public InstrumentOverrides(final String groupIdArg,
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
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, priceBasisArg,
                    contractMultiplierArg, null);
        }

        /// The overrides before T-0289: no price basis or contract multiplier.
        ///
        /// @param groupIdArg                the assigned group id
        /// @param tradingScheduleJsonArg    schedule override
        /// @param rfqQuoteWindowArg         RFQ window override
        /// @param rfqDealersArg             RFQ dealer override
        /// @param priceBandJsonArg          price-band override
        /// @param riskLimitsArg             risk-limit override
        /// @param sessionTypeEligibilityArg eligibility override
        /// @param rfqQuoteWindowTypeArg     RFQ window-type override
        /// @param rfqMinDealersArg          MIN_DEALER threshold override
        public InstrumentOverrides(final String groupIdArg,
                                   final @Nullable String tradingScheduleJsonArg,
                                   final @Nullable Duration rfqQuoteWindowArg,
                                   final @Nullable Set<String> rfqDealersArg,
                                   final @Nullable String priceBandJsonArg,
                                   final @Nullable RiskLimitsConfig riskLimitsArg,
                                   final @Nullable Set<TradingMode> sessionTypeEligibilityArg,
                                   final @Nullable RfqWindowType rfqQuoteWindowTypeArg,
                                   final @Nullable Integer rfqMinDealersArg) {
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg, priceBandJsonArg,
                    riskLimitsArg, sessionTypeEligibilityArg, rfqQuoteWindowTypeArg, rfqMinDealersArg, null, null);
        }

        /// Back-compatible constructor without the T-0162 RFQ window-type /
        /// min-dealers instrument-tier overrides (they default to `null` —
        /// resolution falls through to group → venue for those fields).
        ///
        /// @param groupIdArg               the assigned group id
        /// @param tradingScheduleJsonArg   schedule override
        /// @param rfqQuoteWindowArg        RFQ window override
        /// @param rfqDealersArg            RFQ dealer override
        /// @param priceBandJsonArg         price-band override
        /// @param riskLimitsArg            risk-limit override
        /// @param sessionTypeEligibilityArg eligibility override
        public InstrumentOverrides(final String groupIdArg,
                                   final @Nullable String tradingScheduleJsonArg,
                                   final @Nullable Duration rfqQuoteWindowArg,
                                   final @Nullable Set<String> rfqDealersArg,
                                   final @Nullable String priceBandJsonArg,
                                   final @Nullable RiskLimitsConfig riskLimitsArg,
                                   final @Nullable Set<TradingMode> sessionTypeEligibilityArg) {
            this(groupIdArg, tradingScheduleJsonArg, rfqQuoteWindowArg, rfqDealersArg,
                    priceBandJsonArg, riskLimitsArg, sessionTypeEligibilityArg, null, null, null, null);
        }

        /// The overrides of an instrument: its group and its configuration overrides (T-0311).
        ///
        /// @param instrument the instrument
        /// @return its overrides
        public static InstrumentOverrides of(final Instrument instrument) {
            InstrumentConfigOverrides o = instrument.configOverrides();
            return new InstrumentOverrides(instrument.groupId(), o.tradingScheduleJson(), o.rfqQuoteWindow(),
                    o.rfqDealers(), o.priceBandJson(), o.riskLimits(), o.sessionTypeEligibility(),
                    o.rfqQuoteWindowType(), o.rfqMinDealers(), o.priceBasis(), o.contractMultiplier(),
                    o.rfqQuotePresentation(), o.rfqDealersPerRequestMin(), o.rfqDealersPerRequestMax(),
                    o.rfqDisclosure(), o.rfqAnonymousMinDealers(), o.rfqDealerFeedback(), o.rfqShowSizeToDealers(),
                    o.rfqMinQuoteSize(), o.rfqQuoteLife());
        }
    }

    /// Venue-default lookup. The resolver consults this for tier-3 values.
    /// Implementations typically delegate to `SystemConfigService` and/or
    /// `MarketProperties`; they must return non-null values for every field
    /// (the venue tier is the floor of resolution).
    public interface VenueDefaultsLookup {
        /// The venue-tier trading-schedule baseline.
        ///
        /// @return the venue-default trading-schedule JSON, or null if none is set
        @Nullable String tradingScheduleJson();

        /// The venue-tier RFQ quote-window baseline.
        ///
        /// @return the venue-default RFQ quote window (non-null)
        Duration rfqQuoteWindow();

        /// The venue-tier RFQ dealer-set baseline.
        ///
        /// @return the venue-default RFQ dealer set (non-null)
        Set<String> rfqDealers();

        /// The venue-tier price-band baseline.
        ///
        /// @return the venue-default price-band JSON, or null if none is set
        @Nullable String priceBandJson();

        /// The venue-tier risk-limits baseline.
        ///
        /// @return the venue-default risk limits (non-null)
        RiskLimitsConfig riskLimits();

        /// The venue-tier session-type eligibility baseline.
        ///
        /// @return the venue-default session-type eligibility set (non-null)
        Set<TradingMode> sessionTypeEligibility();

        /// T-0161: venue-default RFQ window-type (resolution floor; non-null).
        ///
        /// @return the venue-default RFQ window type
        RfqWindowType rfqQuoteWindowType();

        /// T-0161: venue-default MIN_DEALER threshold (resolution floor).
        ///
        /// @return the venue-default minimum dealer count
        int rfqMinDealers();

        /// T-0289: venue-default price basis (resolution floor): PER_UNIT.
        ///
        /// @return the venue-default price basis
        default PriceBasis priceBasis() {
            return PriceBasis.PER_UNIT;
        }

        /// T-0289: venue-default contract multiplier (resolution floor): 1.
        ///
        /// @return the venue-default contract multiplier
        default long contractMultiplier() {
            return 1L;
        }

        /// T-0303: venue-default RFQ quote presentation (resolution floor): LIVE.
        ///
        /// @return the venue-default quote presentation
        default QuotePresentation rfqQuotePresentation() {
            return QuotePresentation.LIVE;
        }

        /// T-0311: venue-default dealers-per-request minimum (resolution floor),
        /// `market.rfq.dealers-per-request.min`: 1.
        ///
        /// @return the venue-default minimum
        default int rfqDealersPerRequestMin() {
            return InstrumentEffectiveConfig.DEFAULT_DEALERS_PER_REQUEST_MIN;
        }

        /// T-0311: venue-default dealers-per-request maximum (resolution floor),
        /// `market.rfq.dealers-per-request.max`: by default `market.rfq.max-dealers`.
        ///
        /// @return the venue-default maximum
        default int rfqDealersPerRequestMax() {
            return InstrumentEffectiveConfig.DEFAULT_DEALERS_PER_REQUEST_MAX;
        }

        /// T-0313: venue-default RFQ disclosure model (resolution floor),
        /// `market.rfq.anonymization.strategy`: ANONYMOUS.
        ///
        /// @return the venue-default disclosure model
        default RfqDisclosure rfqDisclosure() {
            return RfqDisclosure.ANONYMOUS;
        }

        /// T-0313: venue-default anonymous minimum (resolution floor),
        /// `market.rfq.anonymization.min-dealers`: 1.
        ///
        /// @return the venue-default anonymous minimum
        default int rfqAnonymousMinDealers() {
            return InstrumentEffectiveConfig.DEFAULT_ANONYMOUS_MIN_DEALERS;
        }

        /// T-0314: venue-default RFQ dealer-feedback level (resolution floor),
        /// `market.rfq.dealer-feedback`: TRADED_AWAY.
        ///
        /// @return the venue-default dealer-feedback level
        default RfqDealerFeedback rfqDealerFeedback() {
            return RfqDealerFeedback.TRADED_AWAY;
        }

        /// T-0312: venue-default RFQ size disclosure (resolution floor),
        /// `market.rfq.show-size-to-dealers`: shown.
        ///
        /// @return whether the venue's RFQ invitations carry the size
        default boolean rfqShowSizeToDealers() {
            return true;
        }

        /// T-0358: venue-default RFQ minimum quote size (resolution floor),
        /// `market.rfq.min-quote-size`: 0, none.
        ///
        /// @return the smallest size the venue's RFQ quotes may state and acceptances take
        default long rfqMinQuoteSize() {
            return 0L;
        }

        /// T-0361: venue-default RFQ quote life (resolution floor), `market.rfq.quote-life`:
        /// PAST_CLOSE.
        ///
        /// @return whether the venue's RFQ quotes may stay good after quoting closes
        default RfqQuoteLife rfqQuoteLife() {
            return RfqQuoteLife.PAST_CLOSE;
        }
    }

    /// Listener fired on the rebuild thread for each field whose resolved
    /// value differs from the pre-rebuild value. The cast in the
    /// listener body is verified by the typed `GroupableField<T>` constant.
    @FunctionalInterface
    public interface EffectiveConfigChangeListener {
        /// Called once per changed field after a rebuild.
        ///
        /// @param instrumentId the instrument whose effective config changed
        /// @param field        the field that changed
        /// @param oldValue     the pre-rebuild value (may be null)
        /// @param newValue     the post-rebuild value (may be null)
        /// @param source       the origin of the change
        void onEffectiveConfigChanged(int instrumentId,
                                       GroupableField<?> field,
                                       @Nullable Object oldValue,
                                       @Nullable Object newValue,
                                       ChangeSource source);
    }

    private final ConcurrentHashMap<Integer, InstrumentEffectiveConfig> cache =
            new ConcurrentHashMap<>();
    /// T-0289: each cached instrument's notional basis, kept beside its config so the order path
    /// reads it without allocating.
    private final ConcurrentHashMap<Integer, NotionalBasis> notionalBases = new ConcurrentHashMap<>();
    private final InstrumentOverridesLookup instrumentLookup;
    private final InstrumentGroupCatalog groupCatalog;
    private final VenueDefaultsLookup venueDefaults;
    private final List<EffectiveConfigChangeListener> listeners = new CopyOnWriteArrayList<>();

    /// Creates a resolver with the given lookups.
    ///
    /// @param instrumentLookupArg the per-instrument override lookup (tier 1)
    /// @param groupCatalogArg     the group catalog (tier 2)
    /// @param venueDefaultsArg    the venue-default lookup (tier 3)
    public InstrumentEffectiveConfigResolver(final InstrumentOverridesLookup instrumentLookupArg,
                                              final InstrumentGroupCatalog groupCatalogArg,
                                              final VenueDefaultsLookup venueDefaultsArg) {
        this.instrumentLookup = instrumentLookupArg;
        this.groupCatalog = groupCatalogArg;
        this.venueDefaults = venueDefaultsArg;
    }

    /// The venue tier of resolution, as given at construction (T-0311).
    ///
    /// @return the venue defaults
    public VenueDefaultsLookup venueDefaults() {
        return venueDefaults;
    }

    // ------------------------------------------------------------------
    // Hot-path readers — lock-free, allocation-free
    // ------------------------------------------------------------------

    /// Returns the cached effective config for the given instrument.
    /// Triggers a synchronous rebuild on cache miss (cold start; rare).
    ///
    /// @param instrumentId the instrument id
    /// @return the cached effective config
    public InstrumentEffectiveConfig effective(final int instrumentId) {
        InstrumentEffectiveConfig ec = cache.get(instrumentId);
        if (ec == null) {
            ec = resolve(instrumentId);
            store(instrumentId, ec);
        }
        return ec;
    }

    /// T-0289: the instrument's notional basis, from the cached config; allocation-free once cached.
    ///
    /// @param instrumentId the instrument id
    /// @return the basis
    @Override
    public NotionalBasis notionalBasis(final int instrumentId) {
        NotionalBasis basis = notionalBases.get(instrumentId);
        if (basis == null) {
            effective(instrumentId);
            basis = notionalBases.getOrDefault(instrumentId, NotionalBasis.DEFAULT);
        }
        return basis;
    }

    private void store(final int instrumentId, final InstrumentEffectiveConfig ec) {
        cache.put(instrumentId, ec);
        notionalBases.put(instrumentId, ec.priceBasis() == PriceBasis.PER_UNIT && ec.contractMultiplier() == 1L
                ? NotionalBasis.DEFAULT : new NotionalBasis(ec.priceBasis(), ec.contractMultiplier()));
    }

    /// Returns the resolved value for one typed field.
    ///
    /// @param instrumentId the instrument id
    /// @param field        the typed field constant
    /// @param <T>          the field's value type
    /// @return the resolved value (may be null only for nullable fields)
    @Override
    public <T> @Nullable T effectiveValue(final int instrumentId, final GroupableField<T> field) {
        return effective(instrumentId).value(field);
    }

    // ------------------------------------------------------------------
    // Rebuild — called from the command-drain thread
    // ------------------------------------------------------------------

    /// Rebuilds the cache entry for the given instrument and fires
    /// `EffectiveConfigChangeListener` for each field whose resolved
    /// value changed. Safe to call when the instrument has no prior
    /// cache entry — fires no listener events in that case.
    ///
    /// @param instrumentId the instrument id
    /// @param source       the change source for listener notification
    public void rebuildForInstrument(final int instrumentId, final ChangeSource source) {
        InstrumentEffectiveConfig oldEc = cache.get(instrumentId);
        InstrumentEffectiveConfig newEc = resolve(instrumentId);
        store(instrumentId, newEc);
        if (oldEc != null) {
            fireFieldDiffs(instrumentId, oldEc, newEc, source);
        }
    }

    /// Rebuilds every instrument currently assigned to the given group.
    /// Used when a group's configuration changes.
    ///
    /// @param groupId the group whose member instruments should be rebuilt
    /// @param source  the change source for listener notification
    public void rebuildForGroup(final String groupId, final ChangeSource source) {
        Set<Integer> ids = groupCatalog.instrumentsInGroup(groupId);
        for (final int id : ids) {
            rebuildForInstrument(id, source);
        }
    }

    /// Rebuilds every cached entry. Used when a venue default flips
    /// (rare; only fields that participate in tier-3 resolution).
    ///
    /// @param source the change source for listener notification
    public void rebuildAll(final ChangeSource source) {
        for (final Integer id : cache.keySet()) {
            rebuildForInstrument(id, source);
        }
    }

    /// Removes the cache entry for the given instrument (e.g., on delist).
    ///
    /// @param instrumentId the instrument whose cache entry to remove
    public void evict(final int instrumentId) {
        cache.remove(instrumentId);
        notionalBases.remove(instrumentId);
    }

    // ------------------------------------------------------------------
    // Listeners
    // ------------------------------------------------------------------

    /// Registers a listener for effective-config change events.
    ///
    /// @param listener the listener to register
    public void onEffectiveConfigChanged(final EffectiveConfigChangeListener listener) {
        listeners.add(listener);
    }

    // ------------------------------------------------------------------
    // Resolution
    // ------------------------------------------------------------------

    private InstrumentEffectiveConfig resolve(final int instrumentId) {
        InstrumentOverrides overrides = instrumentLookup.find(instrumentId);
        String groupId = overrides != null
                ? overrides.groupId()
                : InstrumentGroup.DEFAULT_GROUP_ID;
        InstrumentGroup group = groupCatalog.find(groupId).orElse(null);
        return resolve(instrumentId, overrides, group, venueDefaults);
    }

    /// Resolves one instrument's configuration from the given tiers, without the cache (T-0311).
    /// The services' checks use it to resolve the state a change would leave.
    ///
    /// @param instrumentId  the instrument id
    /// @param overrides     the instrument's overrides and group id, or null for none
    /// @param group         the instrument's group, or null when it has none registered
    /// @param venueDefaults the venue tier
    /// @return the resolved configuration
    public static InstrumentEffectiveConfig resolve(final int instrumentId,
                                                    final @Nullable InstrumentOverrides overrides,
                                                    final @Nullable InstrumentGroup group,
                                                    final VenueDefaultsLookup venueDefaults) {
        String groupId = overrides != null
                ? overrides.groupId()
                : InstrumentGroup.DEFAULT_GROUP_ID;

        // GroupableField is a typed sentinel class (not an enum) so we
        // use a small HashMap; built on rebuild only, never on the hot path.
        Map<GroupableField<?>, ResolutionTier> tier = new HashMap<>();

        String schedule = pickString(
                overrides != null ? overrides.tradingScheduleJson() : null,
                group != null ? group.tradingScheduleJson() : null,
                venueDefaults.tradingScheduleJson(),
                GroupableField.TRADING_SCHEDULE_JSON, tier);
        Duration window = pickNonNull(
                overrides != null ? overrides.rfqQuoteWindow() : null,
                group != null ? group.rfqQuoteWindow() : null,
                venueDefaults.rfqQuoteWindow(),
                GroupableField.RFQ_QUOTE_WINDOW, tier);
        // T-0304: an empty dealer list counts as none, so it does not hide the next tier's.
        Set<String> dealers = pickNonNull(
                overrides != null ? nonEmpty(overrides.rfqDealers()) : null,
                group != null ? nonEmpty(group.rfqDealers()) : null,
                venueDefaults.rfqDealers(),
                GroupableField.RFQ_DEALERS, tier);
        String band = pickString(
                overrides != null ? overrides.priceBandJson() : null,
                group != null ? group.priceBandJson() : null,
                venueDefaults.priceBandJson(),
                GroupableField.PRICE_BAND_JSON, tier);
        RiskLimitsConfig risk = pickNonNull(
                overrides != null ? overrides.riskLimits() : null,
                group != null ? group.riskLimits() : null,
                venueDefaults.riskLimits(),
                GroupableField.RISK_LIMITS, tier);
        Set<TradingMode> eligibility = pickNonNull(
                overrides != null ? overrides.sessionTypeEligibility() : null,
                group != null ? group.sessionTypeEligibility() : null,
                venueDefaults.sessionTypeEligibility(),
                GroupableField.SESSION_TYPE_ELIGIBILITY, tier);
        // RFQ window-type + min-dealers. Per-instrument (tier 1) sourced from
        // the instrument's overrides (T-0162); resolution is instrument →
        // group → venue, consistent with the other group-able fields.
        RfqWindowType windowType = pickNonNull(
                overrides != null ? overrides.rfqQuoteWindowType() : null,
                group != null ? group.rfqQuoteWindowType() : null,
                venueDefaults.rfqQuoteWindowType(),
                GroupableField.RFQ_QUOTE_WINDOW_TYPE, tier);
        Integer minDealers = pickNonNull(
                overrides != null ? overrides.rfqMinDealers() : null,
                group != null ? group.rfqMinDealers() : null,
                venueDefaults.rfqMinDealers(),
                GroupableField.RFQ_MIN_DEALERS, tier);
        // T-0289: the notional basis, instrument → group → venue.
        PriceBasis priceBasis = pickNonNull(
                overrides != null ? overrides.priceBasis() : null,
                group != null ? group.priceBasis() : null,
                venueDefaults.priceBasis(),
                GroupableField.PRICE_BASIS, tier);
        Long multiplier = pickNonNull(
                overrides != null ? overrides.contractMultiplier() : null,
                group != null ? group.contractMultiplier() : null,
                venueDefaults.contractMultiplier(),
                GroupableField.CONTRACT_MULTIPLIER, tier);
        // T-0303: when the requester is shown the quotes, instrument → group → venue.
        QuotePresentation presentation = pickNonNull(
                overrides != null ? overrides.rfqQuotePresentation() : null,
                group != null ? group.rfqQuotePresentation() : null,
                venueDefaults.rfqQuotePresentation(),
                GroupableField.RFQ_QUOTE_PRESENTATION, tier);
        // T-0311: the dealers-per-request bounds, each instrument → group → venue on its own.
        Integer perRequestMin = pickNonNull(
                overrides != null ? overrides.rfqDealersPerRequestMin() : null,
                group != null ? group.rfqDealersPerRequestMin() : null,
                venueDefaults.rfqDealersPerRequestMin(),
                GroupableField.RFQ_DEALERS_PER_REQUEST_MIN, tier);
        Integer perRequestMax = pickNonNull(
                overrides != null ? overrides.rfqDealersPerRequestMax() : null,
                group != null ? group.rfqDealersPerRequestMax() : null,
                venueDefaults.rfqDealersPerRequestMax(),
                GroupableField.RFQ_DEALERS_PER_REQUEST_MAX, tier);
        // T-0313: the disclosure model and the anonymous minimum, each instrument → group → venue.
        RfqDisclosure disclosure = pickNonNull(
                overrides != null ? overrides.rfqDisclosure() : null,
                group != null ? group.rfqDisclosure() : null,
                venueDefaults.rfqDisclosure(),
                GroupableField.RFQ_DISCLOSURE, tier);
        Integer anonymousMin = pickNonNull(
                overrides != null ? overrides.rfqAnonymousMinDealers() : null,
                group != null ? group.rfqAnonymousMinDealers() : null,
                venueDefaults.rfqAnonymousMinDealers(),
                GroupableField.RFQ_ANONYMOUS_MIN_DEALERS, tier);
        // T-0314: the dealer-feedback level, instrument → group → venue.
        RfqDealerFeedback feedback = pickNonNull(
                overrides != null ? overrides.rfqDealerFeedback() : null,
                group != null ? group.rfqDealerFeedback() : null,
                venueDefaults.rfqDealerFeedback(),
                GroupableField.RFQ_DEALER_FEEDBACK, tier);
        // T-0312: size disclosure, instrument → group → venue.
        Boolean showSize = pickNonNull(
                overrides != null ? overrides.rfqShowSizeToDealers() : null,
                group != null ? group.rfqShowSizeToDealers() : null,
                venueDefaults.rfqShowSizeToDealers(),
                GroupableField.RFQ_SHOW_SIZE_TO_DEALERS, tier);
        // T-0358: the minimum quote size, instrument → group → venue.
        Long minQuoteSize = pickNonNull(
                overrides != null ? overrides.rfqMinQuoteSize() : null,
                group != null ? group.rfqMinQuoteSize() : null,
                venueDefaults.rfqMinQuoteSize(),
                GroupableField.RFQ_MIN_QUOTE_SIZE, tier);
        // T-0361: the quote life, instrument → group → venue.
        RfqQuoteLife quoteLife = pickNonNull(
                overrides != null ? overrides.rfqQuoteLife() : null,
                group != null ? group.rfqQuoteLife() : null,
                venueDefaults.rfqQuoteLife(),
                GroupableField.RFQ_QUOTE_LIFE, tier);

        return new InstrumentEffectiveConfig(
                instrumentId, groupId,
                schedule, window, dealers, band, risk, eligibility,
                windowType, minDealers, priceBasis, multiplier, presentation,
                perRequestMin, perRequestMax, disclosure, anonymousMin, feedback, showSize, minQuoteSize,
                quoteLife, Map.copyOf(tier));
    }

    private static @Nullable Set<String> nonEmpty(final @Nullable Set<String> dealers) {
        return dealers == null || dealers.isEmpty() ? null : dealers;
    }

    private static <T> @Nullable T pickString(final @Nullable T inst, final @Nullable T grp,
                                              final @Nullable T venue,
                                              final GroupableField<?> field,
                                              final Map<GroupableField<?>, ResolutionTier> tier) {
        if (inst != null) { tier.put(field, ResolutionTier.INSTRUMENT); return inst; }
        if (grp  != null) { tier.put(field, ResolutionTier.GROUP);      return grp;  }
        tier.put(field, ResolutionTier.VENUE);
        return venue;
    }

    private static <T> T pickNonNull(final @Nullable T inst, final @Nullable T grp, final T venue,
                                      final GroupableField<?> field,
                                      final Map<GroupableField<?>, ResolutionTier> tier) {
        if (inst != null) { tier.put(field, ResolutionTier.INSTRUMENT); return inst; }
        if (grp  != null) { tier.put(field, ResolutionTier.GROUP);      return grp;  }
        tier.put(field, ResolutionTier.VENUE);
        return venue;
    }

    private void fireFieldDiffs(final int instrumentId,
                                 final InstrumentEffectiveConfig oldEc,
                                 final InstrumentEffectiveConfig newEc,
                                 final ChangeSource source) {
        fireIfChanged(instrumentId, GroupableField.TRADING_SCHEDULE_JSON,
                oldEc.tradingScheduleJson(), newEc.tradingScheduleJson(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_QUOTE_WINDOW,
                oldEc.rfqQuoteWindow(), newEc.rfqQuoteWindow(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_DEALERS,
                oldEc.rfqDealers(), newEc.rfqDealers(), source);
        fireIfChanged(instrumentId, GroupableField.PRICE_BAND_JSON,
                oldEc.priceBandJson(), newEc.priceBandJson(), source);
        fireIfChanged(instrumentId, GroupableField.RISK_LIMITS,
                oldEc.riskLimits(), newEc.riskLimits(), source);
        fireIfChanged(instrumentId, GroupableField.SESSION_TYPE_ELIGIBILITY,
                oldEc.sessionTypeEligibility(), newEc.sessionTypeEligibility(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_QUOTE_WINDOW_TYPE,
                oldEc.rfqQuoteWindowType(), newEc.rfqQuoteWindowType(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_MIN_DEALERS,
                oldEc.rfqMinDealers(), newEc.rfqMinDealers(), source);
        fireIfChanged(instrumentId, GroupableField.PRICE_BASIS,
                oldEc.priceBasis(), newEc.priceBasis(), source);
        fireIfChanged(instrumentId, GroupableField.CONTRACT_MULTIPLIER,
                oldEc.contractMultiplier(), newEc.contractMultiplier(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_QUOTE_PRESENTATION,
                oldEc.rfqQuotePresentation(), newEc.rfqQuotePresentation(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_DEALERS_PER_REQUEST_MIN,
                oldEc.rfqDealersPerRequestMin(), newEc.rfqDealersPerRequestMin(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_DEALERS_PER_REQUEST_MAX,
                oldEc.rfqDealersPerRequestMax(), newEc.rfqDealersPerRequestMax(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_DISCLOSURE,
                oldEc.rfqDisclosure(), newEc.rfqDisclosure(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_ANONYMOUS_MIN_DEALERS,
                oldEc.rfqAnonymousMinDealers(), newEc.rfqAnonymousMinDealers(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_DEALER_FEEDBACK,
                oldEc.rfqDealerFeedback(), newEc.rfqDealerFeedback(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_SHOW_SIZE_TO_DEALERS,
                oldEc.rfqShowSizeToDealers(), newEc.rfqShowSizeToDealers(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_MIN_QUOTE_SIZE,
                oldEc.rfqMinQuoteSize(), newEc.rfqMinQuoteSize(), source);
        fireIfChanged(instrumentId, GroupableField.RFQ_QUOTE_LIFE,
                oldEc.rfqQuoteLife(), newEc.rfqQuoteLife(), source);
    }

    private void fireIfChanged(final int instrumentId, final GroupableField<?> field,
                                final @Nullable Object oldValue, final @Nullable Object newValue,
                                final ChangeSource source) {
        if (Objects.equals(oldValue, newValue)) {
            return;
        }
        for (final EffectiveConfigChangeListener l : listeners) {
            try {
                l.onEffectiveConfigChanged(instrumentId, field, oldValue, newValue, source);
            } catch (final Exception ignored) { /* listener-isolation per ADR 015 */ }
        }
    }
}
