/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import com.soliscode.market.api.fixmd.spi.MdFixFormatPlugin;
import com.soliscode.market.api.fixmd.spi.PluginManifest;
import com.soliscode.market.app.plugin.PluginClassLoader;
import com.soliscode.market.app.plugin.PluginClassLoaderConfiguration;
import com.soliscode.market.app.plugin.PluginDiscovery;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.fixmd.DictionaryMerger;
import com.soliscode.market.marketdata.fixmd.FrameSlotWriterPool;
import com.soliscode.market.marketdata.fixmd.MarketDataProfile;
import com.soliscode.market.marketdata.fixmd.MdFixAcceptorBridge;
import com.soliscode.market.marketdata.fixmd.MdFixEventDispatcher;
import com.soliscode.market.marketdata.fixmd.MdFixPluginRegistry;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriber;
import com.soliscode.market.marketdata.fixmd.MdFixSubscriptionRegistry;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventQueue;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventSink;
import com.soliscode.market.marketdata.fixmd.admin.AdminEventWriterThread;
import com.soliscode.market.marketdata.fixmd.metrics.MdFixMetrics;
import com.soliscode.market.session.dialect.DialectIdentity;
import com.soliscode.market.session.dialect.SessionDialectResolver;

import io.micrometer.core.instrument.MeterRegistry;

/// Spring `@Configuration` wiring the F-038 FIX market-data plugin subsystem.
///
/// All beans are created only when `market.md-fix.enabled=true`; the default
/// (`false`) leaves the subsystem dormant so existing topologies continue to use
/// F-026's direct path without any plugin discovery.
@Configuration
@EnableConfigurationProperties(MdFixProperties.class)
@Import(PluginClassLoaderConfiguration.class)
@ConditionalOnProperty(name = "market.md-fix.enabled", havingValue = "true")
public class MdFixConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(MdFixConfiguration.class);

    /// Creates the configuration class. Bean methods do the actual wiring.
    public MdFixConfiguration() { }

    /// Holds the per-plugin and venue-wide Micrometer counters / gauges.
    ///
    /// @param meterRegistry the application meter registry
    /// @return the metrics holder
    @Bean
    public MdFixMetrics mdFixMetrics(final MeterRegistry meterRegistry) {
        return new MdFixMetrics(meterRegistry);
    }

    /// Bounded MPSC queue draining admin events from every
    /// [com.soliscode.market.marketdata.fixmd.SafePluginProxy] to the
    /// single [AdminEventWriterThread].
    ///
    /// @param properties the FIX MD properties tree
    /// @return the admin-event queue
    @Bean
    public AdminEventQueue adminEventQueue(final MdFixProperties properties) {
        return new AdminEventQueue(properties.adminPipeline().queueCapacity());
    }

    /// Default sink that logs drained admin events. In production this is replaced
    /// by an `AdminBroadcastChannel`-backed sink wired in a separate configuration
    /// (see [`project_admin_command_cross_process_gap.md`]).
    ///
    /// @return a no-op sink that lets the writer thread consume events without
    ///         publishing
    @Bean
    public AdminEventSink adminEventSink() {
        return event -> {
            // P2 placeholder: cross-process AdminBroadcastChannel wiring lands in a
            // follow-up task.
        };
    }

    /// Single drain thread for the admin pipeline.
    ///
    /// @param queue the source queue
    /// @param sink  the destination sink
    /// @return the writer (lifecycle managed by the registry's start / stop hooks)
    @Bean(destroyMethod = "stop")
    public AdminEventWriterThread adminEventWriterThread(
            final AdminEventQueue queue, final AdminEventSink sink) {
        final AdminEventWriterThread thread = new AdminEventWriterThread(queue, sink);
        thread.start();
        return thread;
    }

    /// Boot-time-only dictionary merger.
    ///
    /// @return the merger
    @Bean
    public DictionaryMerger dictionaryMerger() {
        return new DictionaryMerger();
    }

    /// Discovers `MdFixFormatPlugin` providers (`PluginDiscovery`, T-0413) and builds the
    /// per-plugin catalogue.
    ///
    /// @param merger      the dictionary merger
    /// @param metrics     the metrics holder
    /// @param queue       the admin-event queue
    /// @param writer      the admin-event writer
    /// @param properties  the FIX MD properties tree
    /// @param pluginClassLoader the class path and the plugin directory (T-0413)
    /// @return the started registry
    @Bean(destroyMethod = "stop")
    public MdFixPluginRegistry mdFixPluginRegistry(
            final DictionaryMerger merger,
            final MdFixMetrics metrics,
            final AdminEventQueue queue,
            final AdminEventWriterThread writer,
            final MdFixProperties properties,
            final PluginClassLoader pluginClassLoader) {

        // T-0034: boot-time format enablement (ADR-034). Every format on the
        // classpath is discovered, but only enabled ones are activated, so a venue
        // can run FIX 4.4 only, FIX 5.0 SP2 only, or both. A format is enabled
        // unless its per-plugin config sets `enabled=false`
        // (`market.md-fix.plugins.<formatId>.config.enabled`).
        // T-0413: through the plugin class loader, the class path and market.plugins.directory.
        final List<MdFixFormatPlugin> plugins = PluginDiscovery.discover(MdFixFormatPlugin.class,
                pluginClassLoader, p -> p.manifest().formatId(), MdFixFormatPlugin::pluginApiVersion,
                formatId -> isFormatEnabled(formatId, properties));
        final Map<String, Map<String, String>> pluginConfig = new HashMap<>();
        properties.plugins().forEach((id, entry) -> pluginConfig.put(id, entry.config()));

        final long windowNanos =
                (long) properties.pluginDegraded().windowSeconds() * 1_000_000_000L;
        final MdFixPluginRegistry.RegistryConfig cfg = new MdFixPluginRegistry.RegistryConfig(
                properties.pluginDegraded().consecutiveFailures(),
                windowNanos,
                properties.adminPipeline().perPluginPoolCapacity(),
                pluginConfig);

        final MdFixPluginRegistry registry = new MdFixPluginRegistry(
                plugins, merger, metrics, queue, writer, cfg);
        registry.start();
        return registry;
    }

    /// Constructs the matching-thread event dispatcher. Fan-out work landed in
    /// T-0109 sub-scope E.3: per-event subscriber iteration, encode-once per
    /// plugin, per-subscriber [com.soliscode.market.marketdata.fixmd.FrameSlot]
    /// populate + offer to the bound writer.
    ///
    /// @param registry       the plugin registry
    /// @param subscriptions  the F-038 subscription registry (CoW snapshot reads)
    /// @param writerPool     the per-session-affinity writer pool
    /// @return the dispatcher
    @Bean
    public MdFixEventDispatcher mdFixEventDispatcher(
            final MdFixPluginRegistry registry,
            final MdFixSubscriptionRegistry subscriptions,
            final FrameSlotWriterPool writerPool) {
        return new MdFixEventDispatcher(registry, subscriptions, writerPool);
    }

    /// Lock-free CoW subscription registry shared between the QFJ session
    /// threads (writers) and the matching dispatch thread (reader).
    ///
    /// @return the subscription registry
    @Bean
    public MdFixSubscriptionRegistry mdFixSubscriptionRegistry() {
        return new MdFixSubscriptionRegistry();
    }

    /// Encapsulates the QFJ acceptor-side concerns: SessionID → F-038 Session
    /// translation, subscribe / unsubscribe / disconnect delegation, synthetic
    /// `InitialSnapshotRequest` queue per design.md §4.4.2, and dispatch
    /// flyweights. `MarketDataFIXAcceptor` delegates to this bridge when the
    /// F-038 plugin subsystem is enabled.
    ///
    /// @param dispatcher     the matching-thread dispatcher
    /// @param subscriber     the subscribe-time helper
    /// @param depthCacheStore the depth cache (drained by the snapshot loop)
    /// @param marketData     market-data properties (snapshot depth sizing)
    /// @param deliveryModel  T-0167 delivery model (default EVENTUALLY_CONSISTENT)
    /// @param refreshIntervalMillis periodic refresh/convergence cadence in ms (default 500)
    /// @param conflationIntervalMillis conflation window in ms (default 0 = off)
    /// @param latencyMillis  artificial delivery latency in ms (default 0 = no added latency; T-0168)
    /// @param bookDepth      per-profile snapshot depth (default 0 = use market-data.depth)
    /// @param subscribeConsistency snapshot-at-subscribe consistency (default CONSISTENT_CAPTURE)
    /// @param recoveryMode   gap-recovery semantics (default RESUBSCRIBE)
    /// @param replayRingSlots per-instrument REPLAY ring size in RptSeq slots (default 0 = 1024; T-0169)
    /// @param replayRequestCarrier REPLAY request carrier (default AUTO = by FIX version; T-0169)
    /// @param updateTypeMismatch what happens to a request for an update type the delivery model
    ///                       does not offer (default REJECT; T-0216)
    /// @param entryTypePolicy whether the requested entry types decide what a subscriber
    ///                       receives (default HONOUR_REQUEST; T-0216)
    /// @param slowConsumerPolicy what happens to a subscriber after a dropped frame
    ///                       (default RESYNC_AFTER_DROP; T-0216)
    /// @param firms          the firms' sessions (their own conflation settings, T-0259)
    /// @param sessions       the infrastructure sessions (their own conflation settings, T-0259)
    /// @param rfqMarkField   T-0307: the field that marks an RFQ trade print
    ///                       (`market.market-data.rfq-trade-mark.field`, default MD_MKT)
    /// @param rfqMarkValue   T-0307: its value (`market.market-data.rfq-trade-mark.value`, default RFQ)
    /// @return the bridge
    @Bean
    public MdFixAcceptorBridge mdFixAcceptorBridge(
            final MdFixEventDispatcher dispatcher,
            final MdFixSubscriber subscriber,
            final DepthCacheStore depthCacheStore,
            final MarketDataProperties marketData,
            @Value("${market.market-data.profile.delivery-model:EVENTUALLY_CONSISTENT}")
            final MarketDataProfile.DeliveryModel deliveryModel,
            @Value("${market.market-data.profile.refresh-interval-millis:500}")
            final long refreshIntervalMillis,
            @Value("${market.market-data.profile.conflation-interval-millis:0}")
            final long conflationIntervalMillis,
            @Value("${market.market-data.profile.latency-millis:0}")
            final long latencyMillis,
            @Value("${market.market-data.profile.book-depth:0}")
            final int bookDepth,
            @Value("${market.market-data.profile.subscribe-consistency:CONSISTENT_CAPTURE}")
            final MarketDataProfile.SubscribeConsistency subscribeConsistency,
            @Value("${market.market-data.profile.recovery-mode:RESUBSCRIBE}")
            final MarketDataProfile.RecoveryMode recoveryMode,
            @Value("${market.market-data.profile.replay-ring-slots:0}")
            final int replayRingSlots,
            @Value("${market.market-data.profile.replay-request-carrier:AUTO}")
            final MarketDataProfile.ReplayRequestCarrier replayRequestCarrier,
            @Value("${market.market-data.profile.update-type-mismatch:REJECT}")
            final MarketDataProfile.UpdateTypeMismatch updateTypeMismatch,
            @Value("${market.market-data.profile.entry-types:HONOUR_REQUEST}")
            final MarketDataProfile.EntryTypePolicy entryTypePolicy,
            @Value("${market.market-data.profile.slow-consumer:RESYNC_AFTER_DROP}")
            final MarketDataProfile.SlowConsumerPolicy slowConsumerPolicy,
            final ObjectProvider<FirmsProperties> firms,
            final ObjectProvider<SessionsProperties> sessions,
            @Value("${market.market-data.rfq-trade-mark.field:MD_MKT}") final RfqTradeMarkField rfqMarkField,
            @Value("${market.market-data.rfq-trade-mark.value:RFQ}") final String rfqMarkValue) {
        // T-0167/T-0169: assemble the per-venue MarketDataProfile from configuration
        // (built imperatively from @Value scalars, avoiding the nested-record
        // binding fragility). Defaults reproduce pre-T-0167 behaviour.
        final MarketDataProfile profile = new MarketDataProfile(
                deliveryModel,
                refreshIntervalMillis * 1_000_000L,
                conflationIntervalMillis * 1_000_000L,
                latencyMillis * 1_000_000L,
                bookDepth,
                subscribeConsistency,
                recoveryMode,
                replayRingSlots,
                replayRequestCarrier,
                updateTypeMismatch,
                entryTypePolicy,
                slowConsumerPolicy);
        // Size the seq-lock-consistent initial-snapshot reader from the profile
        // book-depth, falling back to market-data.depth (mirrors the SBE provider).
        final int depth = profile.bookDepth() > 0 ? profile.bookDepth()
                : (marketData.depth() > 0 ? marketData.depth() : 10);
        final MdFixAcceptorBridge bridge =
                new MdFixAcceptorBridge(dispatcher, subscriber, depthCacheStore, depth);
        bridge.configureProfile(profile);
        // T-0307 (ADR 049 §8): how an RFQ trade's print is marked; a value the bridge refuses (blank,
        // or not printable ASCII) stops the start.
        try {
            bridge.setRfqTradeMark(rfqMarkField.tag(), rfqMarkValue);
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException("market.market-data.rfq-trade-mark.value is not usable: "
                    + e.getMessage(), e);
        }
        // T-0259: a market-data session's own conflation interval, in place of the venue's.
        final MdSessionConflation conflation =
                MdSessionConflation.from(firms.getIfAvailable(), sessions.getIfAvailable());
        bridge.setSessionConflation(conflation::nanosFor);
        if (conflation.size() > 0) {
            LOG.info("Market data: {} session(s) set their own conflation interval", conflation.size());
        }
        return bridge;
    }

    /// Subscribe-time helper that resolves a session's `formatId` (via the
    /// dialect resolver), looks up the dense plugin index, and registers a
    /// `SubscriberSnapshot` in `PENDING_SNAPSHOT` state. Bridges the
    /// session-layer dialect binding to the F-038 subscription registry.
    ///
    /// @param pluginRegistry       the plugin registry
    /// @param subscriptionRegistry the F-038 subscription registry
    /// @param dialectResolver      the session-layer dialect resolver
    /// @return the subscriber
    @Bean
    public MdFixSubscriber mdFixSubscriber(
            final MdFixPluginRegistry pluginRegistry,
            final MdFixSubscriptionRegistry subscriptionRegistry,
            final SessionDialectResolver dialectResolver) {
        return new MdFixSubscriber(
                pluginRegistry, subscriptionRegistry, dialectResolver::resolveFormatId);
    }

    // T-0121 Wave 4: `mdFixMessageSink` (QfjMessageSink) and
    // `mdFixWriterPool` (the QFJ MdFixWriterPool) beans retired. The
    // dispatcher now autowires a `FrameSlotWriterPool` from
    // `MdArtioLibraryConfiguration#mdArtioFixWriterPool` — Artio's
    // `Session.trySend(DirectBuffer)` replaces the QFJ
    // `Session.sendToTarget` outbound path.

    /// SenderCompID → formatId dialect resolver, seeded from
    /// `market.md-fix.dialects.*` and `market.md-fix.migration.*`. The mapping
    /// is mutable at runtime — admin paths (`MembershipService.addSession` etc.)
    /// call `addMapping` / `removeMapping` on this resolver.
    ///
    /// @param properties the FIX MD properties tree
    /// @param registry   the plugin registry — used as the manifest source for
    ///                   the resolver's per-Logon plugin lookup
    /// @return the dialect resolver
    @Bean
    public SessionDialectResolver sessionDialectResolver(
            final MdFixProperties properties, final MdFixPluginRegistry registry) {
        return new SessionDialectResolver(
                properties.dialects(),
                formatId -> registry.knownFormatIds().contains(formatId)
                        ? Optional.of(DialectIdentity.of(manifestFor(registry, formatId)))
                        : Optional.empty(),
                properties.hasDefaultDialect() ? properties.defaultDialect() : null);
    }

    /// T-0034 / ADR-034 — market-data Logon authentication strategy that
    /// negotiates `BeginString` / `DefaultApplVerID` against the dialect
    /// resolver (DIA-4 / DIA-5). Consumed by
    /// `ArtioInfrastructureConfiguration.artioFixEngine` (the MD engine) via an
    /// `ObjectProvider`, so it is registered on the MD acceptor only when the
    /// F-038 plugin subsystem is enabled.
    ///
    /// @param dialectResolver the session-layer dialect resolver
    /// @param mdArtioSessions the market-data sessions the MD library holds (T-0259)
    /// @param maxSessions the venue's limit on market-data sessions; 0 for none (T-0259)
    /// @param slotControl T-0266: in a market-data process of a scaled-out layer, refuses a
    ///        participant whose slot the process does not hold
    /// @return the MD Logon authentication strategy
    @Bean
    public MdLogonAuthenticationStrategy mdLogonAuthenticationStrategy(
            final SessionDialectResolver dialectResolver,
            final ObjectProvider<MdArtioSessions> mdArtioSessions,
            @Value("${market.market-data.max-sessions:0}") final int maxSessions,
            final ObjectProvider<MarketDataSlotControl> slotControl) {
        if (maxSessions < 0) {
            throw new IllegalStateException("market.market-data.max-sessions: " + maxSessions + " is negative");
        }
        MdLogonAuthenticationStrategy strategy;
        if (maxSessions == 0) {
            strategy = new MdLogonAuthenticationStrategy(dialectResolver);
        } else {
            LOG.info("Market data: at most {} sessions (market.market-data.max-sessions)", maxSessions);
            strategy = new MdLogonAuthenticationStrategy(dialectResolver, compId -> {
                MdArtioSessions sessions = mdArtioSessions.getIfAvailable();
                return sessions == null ? 0 : sessions.activeSessionsOtherThan(compId);
            }, maxSessions);
        }
        // Looked up at each Logon: the control is built after the engine this strategy goes into.
        strategy.gate((compId, reset) -> {
            MarketDataSlotControl control = slotControl.getIfAvailable();
            return control == null ? null : control.refusal(compId, reset);
        });
        return strategy;
    }

    /// T-0034 / ADR-034 — acceptor-side `DefaultApplVerID (1137)` customisation
    /// for FIXT.1.1 Logon replies. Created only when at least one FIXT.1.1 plugin
    /// is loaded; the value is that plugin's `ApplVerID`. Consumed by
    /// `ArtioInfrastructureConfiguration.artioFixEngine` (the MD engine) and, since
    /// T-0455, by `MdArtioLibraryConfiguration.mdArtioFixLibrary` (the MD library,
    /// which writes the Logons of the sessions it holds). Returns `null` (no bean)
    /// when the venue runs no FIXT.1.1 dialect, leaving the MD engine and library
    /// without any session customisation (FIX 4.4-only behaviour).
    ///
    /// @param registry the plugin registry (source of loaded FIXT manifests)
    /// @return the FIXT Logon customisation strategy, or `null` if no FIXT plugin
    @Bean
    public @Nullable MdFixtLogonCustomisationStrategy mdFixtLogonCustomisationStrategy(
            final MdFixPluginRegistry registry) {
        final NavigableSet<String> fixtApplVerIds = new TreeSet<>();
        for (final PluginManifest mf : registry.loadedManifests()) {
            if ("FIXT.1.1".equals(mf.beginString())) {
                mf.applVerId().ifPresent(fixtApplVerIds::add);
            }
        }
        if (fixtApplVerIds.isEmpty()) {
            return null;
        }
        final String chosen = fixtApplVerIds.first();
        if (fixtApplVerIds.size() > 1) {
            // Out of ADR-034 scope: the acceptor reply Logon carries one
            // DefaultApplVerID; a multi-FIXT-dialect MD acceptor cannot echo a
            // per-session default. Pick deterministically and warn.
            final Logger log = LoggerFactory.getLogger(MdFixConfiguration.class);
            log.warn("Multiple FIXT.1.1 ApplVerIDs loaded {}; acceptor Logon replies will use '{}'",
                    fixtApplVerIds, chosen);
        }
        return new MdFixtLogonCustomisationStrategy(chosen);
    }

    /// T-0034 / ADR-034 — per-message `ApplVerID (1128)` validator (Rule DIC-4).
    /// Maps a session's client `CompID` to its bound `formatId` (via the dialect
    /// resolver) and that `formatId` to its plugin manifest's `ApplVerID`; an
    /// inbound per-message `1128` that is neither absent nor the supported value
    /// is rejected with `SessionRejectReason=18`. Consumed by the MD session
    /// handler (`MdArtioLibraryConfiguration.mdArtioSessionAcquireHandler`).
    ///
    /// @param dialectResolver the session-layer dialect resolver
    /// @param registry        the plugin registry (manifest source)
    /// @return the per-message ApplVerID validator
    @Bean
    public MdApplVerIdValidator mdApplVerIdValidator(
            final SessionDialectResolver dialectResolver, final MdFixPluginRegistry registry) {
        return new MdApplVerIdValidator(
                dialectResolver::resolveFormatId,
                formatId -> registry.knownFormatIds().contains(formatId)
                        ? manifestFor(registry, formatId).applVerId()
                        : Optional.empty());
    }

    /// Runs DIA-3 / DIA-7 / EXT-2 / MIG-4 cross-checks after the registry has
    /// loaded plugins. Throws on first violation collection so boot fails fast.
    ///
    /// @param properties the FIX MD properties tree
    /// @param registry   the plugin registry
    /// @return the validator instance (its `validate()` is invoked once at boot
    ///         by Spring's `InitializingBean` shim below)
    @Bean
    public MdFixPropertiesValidator mdFixPropertiesValidator(
            final MdFixProperties properties, final MdFixPluginRegistry registry) {
        final MdFixPropertiesValidator validator =
                new MdFixPropertiesValidator(properties, registry);
        validator.validate();
        return validator;
    }

    /// Actuator `md.fix.plugins` info contributor.
    ///
    /// @param registry the plugin registry
    /// @return the contributor
    @Bean
    public MdFixPluginsInfoContributor mdPluginsInfoContributor(final MdFixPluginRegistry registry) {
        return new MdFixPluginsInfoContributor(registry);
    }

    /// Actuator `md.fix.sessions` info contributor.
    ///
    /// @param subscriptions the subscription registry
    /// @param resolver      the dialect resolver
    /// @return the contributor
    @Bean
    public MdSessionsInfoContributor mdSessionsInfoContributor(
            final MdFixSubscriptionRegistry subscriptions,
            final SessionDialectResolver resolver) {
        return new MdSessionsInfoContributor(subscriptions, resolver);
    }

    /// Backing counter for the `md.fix.subscriptions.active` Micrometer gauge.
    /// Producers (subscribe / unsubscribe) update this counter; the gauge reads
    /// it on each scrape.
    ///
    /// @param metrics       the metrics holder the gauge is registered with
    /// @param subscriptions the subscription registry seeding the initial count
    /// @return a fresh counter, initialised to zero
    @Bean
    public AtomicLong mdFixActiveSubscriptions(
            final MdFixMetrics metrics, final MdFixSubscriptionRegistry subscriptions) {
        final AtomicLong counter = new AtomicLong(subscriptions.totalSubscriptions());
        metrics.registerActiveSubscriptionsGauge(counter);
        return counter;
    }

    private static PluginManifest manifestFor(
            final MdFixPluginRegistry registry, final String formatId) {
        return registry.loadedManifests().stream()
                .filter(mf -> mf.formatId().equals(formatId))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "registry reports '" + formatId + "' loaded but no manifest available"));
    }

    /// T-0034: a discovered MD format is enabled unless its per-plugin config
    /// explicitly sets `enabled=false`. Default (no config entry / no `enabled`
    /// key) is enabled, preserving pre-T-0034 behaviour for FIX 4.4.
    ///
    /// @param formatId   the plugin's `formatId`
    /// @param properties the FIX MD properties tree
    /// @return `true` if the format should be activated
    private static boolean isFormatEnabled(final String formatId, final MdFixProperties properties) {
        final MdFixProperties.PluginEntry entry = properties.plugins().get(formatId);
        if (entry == null) {
            return true;
        }
        final String enabled = entry.config().get("enabled");
        return enabled == null || !"false".equalsIgnoreCase(enabled.trim());
    }
}
