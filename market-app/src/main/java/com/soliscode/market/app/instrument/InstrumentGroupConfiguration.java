package com.soliscode.market.app.instrument;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.market.api.ChangeSource;
import com.soliscode.market.api.Instrument;
import com.soliscode.market.api.InstrumentGroup;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.NewGroupRequest;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.RiskLimitsConfig;
import com.soliscode.market.api.TradingMode;
import com.soliscode.market.app.config.InstrumentGroupsProperties;
import com.soliscode.market.app.config.InstrumentsProperties;
import com.soliscode.market.app.config.RfqProperties;
import com.soliscode.market.refdata.InMemoryInstrumentGroupService;
import com.soliscode.market.refdata.InMemoryInstrumentService;
import com.soliscode.market.refdata.InstrumentEffectiveConfigResolver;
import com.soliscode.market.transport.admin.AdminBroadcastChannel;
import com.soliscode.market.transport.admin.AdminBroadcastFrame;

/// Wires Feature 033 instrument-group beans for Topology A.
///
/// In Phase B (Topology A only) the resolver runs in shadow mode — wired,
/// warmed at startup, and listening for upstream changes — but consumers
/// (RFQ engine, matching, scheduler, risk) continue to read directly from
/// `Instrument` overrides. Phase C migrates each consumer to call the
/// resolver. Phase D adds Topology B/C broadcast tailing.
///
/// **Construction order**
/// 1. `InMemoryInstrumentGroupService` materializes the implicit DEFAULT group.
/// 2. YAML-declared `market.instrument-groups.groups[]` are seeded via
///    `applyGroupCreated` (bypasses ingress validation; same pattern as
///    `InstrumentBootstrap` for instruments).
/// 3. `InstrumentEffectiveConfigResolver` is constructed with three lookups:
///    instrument-overrides (currently a no-op shim — instrument-level
///    overrides are not yet declared in YAML and will be wired in Phase C
///    when consumers migrate), group catalog, venue defaults.
/// 4. The resolver subscribes to `InstrumentService.onInstrumentCreated`
///    (rebuilds cache for the new instrument) and to
///    `InstrumentGroupService.onGroupUpdated` (rebuilds every instrument in
///    the group).
/// 5. The resolver's cache is warmed for every YAML-seeded instrument.
///
/// **Membership index** is maintained by listening to
/// `InstrumentService.onInstrumentCreated` / `onInstrumentUpdated` and
/// invoking `applyAssignment` on the group service. The index is the source
/// of truth for `instrumentsInGroup(...)` queries.
@Configuration
public class InstrumentGroupConfiguration {

    /// Creates the configuration.
    public InstrumentGroupConfiguration() {}

    /// Creates the in-memory instrument-group service, seeded from YAML.
    ///
    /// @param instrumentService the instrument service (used to maintain
    ///                          the group-membership index)
    /// @param instrumentGroups  instrument-groups properties (source of YAML group config)
    /// @return the seeded group service
    @Bean
    public InMemoryInstrumentGroupService inMemoryInstrumentGroupService(
            final InMemoryInstrumentService instrumentService,
            final InstrumentGroupsProperties ig) {
        InMemoryInstrumentGroupService svc = new InMemoryInstrumentGroupService();

        // Seed YAML-declared groups (bypass ingress validation — local config).
        if (ig.groups() != null) {
            for (InstrumentGroupsProperties.GroupConfig g : ig.groups()) {
                if (g == null || g.groupId() == null || g.groupId().isBlank()) {
                    continue;
                }
                if (svc.findGroup(g.groupId()).isPresent()) {
                    // DEFAULT auto-materialized; skip (or treat as override
                    // — Phase B leaves DEFAULT as venue defaults).
                    continue;
                }
                NewGroupRequest req = new NewGroupRequest(
                        g.groupId(), g.name(),
                        g.tradingScheduleJson(),
                        g.rfqQuoteWindow(),
                        g.rfqDealers(),
                        g.priceBandJson(),
                        toRiskLimits(g.riskLimits()),
                        toTradingModeSet(g.sessionTypeEligibility()));
                InstrumentGroup built = InMemoryInstrumentGroupService.buildGroup(req, 0L);
                svc.applyGroupCreated(built, Principal.SYSTEM, ChangeSource.STARTUP_BASELINE);
            }
        }

        // Maintain the group-membership index from instrument lifecycle events.
        instrumentService.onInstrumentCreated((inst, by) ->
                svc.applyAssignment(inst.id(), null, inst.groupId()));
        instrumentService.onInstrumentUpdated((prev, curr, by) -> {
            if (prev == null || !prev.groupId().equals(curr.groupId())) {
                String old = prev != null ? prev.groupId() : null;
                svc.applyAssignment(curr.id(), old, curr.groupId());
            }
        });

        // Seed the index for instruments already present (e.g., YAML-seeded
        // before this bean was constructed).
        for (Instrument inst : instrumentService.allInstruments()) {
            svc.applyAssignment(inst.id(), null, inst.groupId());
        }

        return svc;
    }

    /// Creates the effective-config resolver, wired to the instrument and
    /// group services and pre-warmed for every known instrument.
    ///
    /// @param instrumentService instrument service (lookup source)
    /// @param groupService      group service (catalog source + change
    ///                          listener target)
    /// @param rfq               RFQ properties (venue defaults)
    /// @param instrumentsProps  instrument catalog properties (per-instrument overrides)
    /// @return the resolver bean
    @Bean
    public InstrumentEffectiveConfigResolver instrumentEffectiveConfigResolver(
            final InMemoryInstrumentService instrumentService,
            final InMemoryInstrumentGroupService groupService,
            final RfqProperties rfq,
            final InstrumentsProperties instrumentsProps) {

        // T-0012 — read per-instrument YAML overrides into the
        // InstrumentOverrides tier so they win over the group tier.
        // Today only RFQ_QUOTE_WINDOW is plumbed through YAML
        // (`market.instruments[].rfq.quote-window`); the other group-able
        // fields will follow as their consumers migrate (Phase C+ scope).
        Map<Integer, Duration> rfqWindowsBySymbol =
                buildPerInstrumentRfqWindows(instrumentsProps);

        InstrumentEffectiveConfigResolver.InstrumentOverridesLookup overrides = id -> {
            return instrumentService.findInstrument(id)
                    .map(inst -> new InstrumentEffectiveConfigResolver.InstrumentOverrides(
                            inst.groupId(),
                            null,
                            rfqWindowsBySymbol.get(inst.id()),
                            null, null, null, null))
                    .orElse(null);
        };

        InstrumentEffectiveConfigResolver.VenueDefaultsLookup venueDefaults =
                new VenueDefaultsFromProperties(rfq);

        InstrumentEffectiveConfigResolver resolver =
                new InstrumentEffectiveConfigResolver(overrides, groupService.catalog(), venueDefaults);

        // Cache rebuild on group changes (fan-out across all instruments in the group)
        groupService.onGroupUpdated((prev, curr, by, src) ->
                resolver.rebuildForGroup(curr.groupId(), src));
        groupService.onGroupCreated((g, by, src) -> {
            // No instruments yet assigned; nothing to rebuild.
        });
        groupService.onGroupDeleted((g, by, src) -> {
            // Pre-condition guarantees no instruments assigned; nothing to rebuild.
        });

        // Cache rebuild on instrument lifecycle events
        instrumentService.onInstrumentCreated((inst, by) ->
                resolver.rebuildForInstrument(inst.id(), ChangeSource.STARTUP_BASELINE));
        instrumentService.onInstrumentUpdated((prev, curr, by) ->
                resolver.rebuildForInstrument(curr.id(), ChangeSource.REST));

        // Warm the cache for instruments already loaded
        for (Instrument inst : instrumentService.allInstruments()) {
            resolver.rebuildForInstrument(inst.id(), ChangeSource.STARTUP_BASELINE);
        }

        return resolver;
    }

    /// Topology B/C primary — wraps the in-memory service with the
    /// broadcast-publishing `CommandLogInstrumentGroupService`. Gated on
    /// `market.admin.broadcast.mode=PRIMARY`.
    ///
    /// On Topology A and on Topology B/C relay (TAILER mode), this bean is
    /// not registered; consumers autowire `InstrumentGroupService` and
    /// receive the `InMemoryInstrumentGroupService` directly (which
    /// implements the interface).
    ///
    /// @param inner   in-memory overlay
    /// @param channel primary-side admin broadcast channel (writer)
    /// @param mapper  Jackson mapper
    /// @return the primary-facing service wrapping `inner`
    @Bean
    @Primary
    @ConditionalOnExpression("'${market.admin.broadcast.mode:}'.equals('PRIMARY')")
    public InstrumentGroupService primaryInstrumentGroupService(
            final InMemoryInstrumentGroupService inner,
            final AdminBroadcastChannel channel,
            final ObjectMapper mapper) {
        return new CommandLogInstrumentGroupService(inner, channel, mapper);
    }

    /// Creates the per-record instrument-group dispatcher for relay processes.
    /// Registered on `market.admin.broadcast.mode=TAILER` and wired into
    /// `ConfigBroadcastTailer`'s extra-handlers list so group records arrive
    /// on the same poll loop + channel — same pattern as
    /// `InstrumentBroadcastTailer`.
    ///
    /// @param inner  the in-memory overlay to populate
    /// @param mapper Jackson mapper
    /// @return the group dispatcher
    @Bean
    @ConditionalOnExpression("'${market.admin.broadcast.mode:}'.equals('TAILER')")
    public Consumer<AdminBroadcastFrame.Decoded> instrumentGroupBroadcastDispatcher(
            final InMemoryInstrumentGroupService inner,
            final ObjectMapper mapper) {
        return new InstrumentGroupBroadcastTailer(inner, mapper);
    }

    /// Builds the per-instrument id-keyed map of RFQ quote-window overrides
    /// declared under `market.instruments[].rfq.quote-window` (T-0012).
    /// Returns an empty map when no per-instrument override is set.
    private static Map<Integer, Duration> buildPerInstrumentRfqWindows(
            final InstrumentsProperties instrumentsProps) {
        if (instrumentsProps.instruments() == null) {
            return Map.of();
        }
        Map<Integer, Duration> result = new HashMap<>();
        for (InstrumentsProperties.InstrumentConfig cfg : instrumentsProps.instruments()) {
            if (cfg == null || cfg.rfq() == null || cfg.rfq().quoteWindow() == null) {
                continue;
            }
            result.put(cfg.id(), cfg.rfq().quoteWindow());
        }
        return Map.copyOf(result);
    }

    @Nullable
    private static RiskLimitsConfig toRiskLimits(
            final InstrumentGroupsProperties.@Nullable RiskLimitsYaml y) {
        if (y == null) {
            return null;
        }
        return new RiskLimitsConfig(y.maxOrderNotional(), y.maxDailyNotional(), y.maxOrderRate());
    }

    @Nullable
    private static Set<TradingMode> toTradingModeSet(
            final @Nullable Set<String> eligibility) {
        if (eligibility == null) {
            return null;
        }
        Set<TradingMode> result = new HashSet<>();
        for (String s : eligibility) {
            if (s == null) {
                continue;
            }
            try {
                result.add(TradingMode.valueOf(s.toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // Validation runs in MarketConfigValidator; this defensive
                // catch avoids an NPE on tolerant binding.
            }
        }
        return result;
    }

    /// Reads venue defaults from `RfqProperties` plus a few static fallbacks.
    /// Returns non-null values for every field — the venue tier is the floor
    /// of resolution.
    private static final class VenueDefaultsFromProperties
            implements InstrumentEffectiveConfigResolver.VenueDefaultsLookup {

        private final RfqProperties rfq;

        VenueDefaultsFromProperties(final RfqProperties rfqArg) {
            this.rfq = rfqArg;
        }

        @Override
        public @Nullable String tradingScheduleJson() {
            return null;
        }

        @Override
        public Duration rfqQuoteWindow() {
            if (rfq.quoteWindow() != null) {
                int seconds = rfq.quoteWindow().timerSeconds();
                if (seconds > 0) {
                    return Duration.ofSeconds(seconds);
                }
            }
            return Duration.ofSeconds(15);
        }

        @Override
        public Set<String> rfqDealers() {
            return Set.of();
        }

        @Override
        public @Nullable String priceBandJson() {
            return null;
        }

        @Override
        public RiskLimitsConfig riskLimits() {
            return RiskLimitsConfig.EMPTY;
        }

        @Override
        public Set<TradingMode> sessionTypeEligibility() {
            return Set.of(TradingMode.ORDER, TradingMode.RFQ, TradingMode.BOTH);
        }

        @Override
        public RfqWindowType rfqQuoteWindowType() {
            if (rfq.quoteWindow() != null && rfq.quoteWindow().defaultType() != null) {
                return RfqWindowType.valueOf(rfq.quoteWindow().defaultType().name());
            }
            return RfqWindowType.TIMER;
        }

        @Override
        public int rfqMinDealers() {
            if (rfq.quoteWindow() != null && rfq.quoteWindow().minDealers() > 0) {
                return rfq.quoteWindow().minDealers();
            }
            return 1;
        }
    }

    /// Read-only convenience accessor for tests; not used by production wiring.
    static List<InstrumentGroupsProperties.GroupConfig> declaredGroups(final InstrumentGroupsProperties ig) {
        return ig.groups() != null ? ig.groups() : List.of();
    }
}
