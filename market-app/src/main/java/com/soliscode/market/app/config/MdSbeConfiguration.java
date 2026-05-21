package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.Collections;
import java.util.List;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.soliscode.market.api.MembershipService;
import com.soliscode.market.app.MarketProperties;
import com.soliscode.market.marketdata.DepthCacheSnapshotProvider;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.sbe.AeronChannelBinding;
import com.soliscode.market.marketdata.sbe.FixControlPlane;
import com.soliscode.market.marketdata.sbe.MdSbeFixControlPlaneAcceptor;
import com.soliscode.market.marketdata.sbe.MembershipServiceEntitlements;
import com.soliscode.market.marketdata.sbe.RingBufferRetransmissionStore;
import com.soliscode.market.marketdata.sbe.SbeDefaultPlugin;
import com.soliscode.market.marketdata.sbe.SnapshotRefresher;
import com.soliscode.market.marketdata.spi.MdSbeChannelBinding;
import com.soliscode.market.marketdata.spi.MdSbeControlPlane;
import com.soliscode.market.marketdata.spi.MdSbeEventDispatcher;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbePluginRegistry;
import com.soliscode.market.marketdata.spi.MdSbeSnapshotProvider;
import com.soliscode.market.marketdata.spi.MdSbeTransportKind;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;

/// Spring bridge for the F-037 MD SBE subsystem.
///
/// Registers the {@link MdSbePluginRegistry} as a Spring bean and merges
/// in the Spring-managed in-tree default plugin + control plane (when
/// they exist in the application context) alongside any plugins
/// `ServiceLoader` discovers from the classpath.
///
/// Per Rule PLG-1 the in-tree default plugin uses the same SPI as
/// third-party plugins. The Spring bridge gives it DI access (config
/// beans, monitoring infra); ServiceLoader exposes it to library
/// consumers without Spring.
///
/// The configuration is gated on `market.md-sbe.enabled` (default
/// `false` in this initial phase — the subsystem is off unless a
/// deployment opts in by setting it to `true`).
///
/// Bound configuration lives in [`MdSbeProperties`] as a record tree —
/// mirrors the F-038 `MdFixProperties` pattern. The previous per-field
/// `@Value` style is gone; bean methods take the properties bean as a
/// parameter and read nested record accessors.
@Configuration
@EnableConfigurationProperties(MdSbeProperties.class)
@ConditionalOnProperty(prefix = "market.md-sbe", name = "enabled", havingValue = "true")
public class MdSbeConfiguration {

    /// Default constructor required by Spring.
    public MdSbeConfiguration() { }

    /// Builds the plugin registry by merging ServiceLoader-discovered
    /// plugins with any Spring-managed `MdSbeFormatPlugin` / `MdSbeControlPlane`
    /// beans. The registry is what the matching-side dispatcher (M4)
    /// + control-plane wiring (M6) consult.
    ///
    /// In Phase 1, no in-tree default plugin bean exists yet (it's
    /// constructed in M3 + wired in M5); the registry boots with
    /// whatever ServiceLoader finds (typically nothing on a vanilla
    /// venue) plus any test plugins on the classpath.
    ///
    /// @param springFormatPlugins Spring-managed format plugin beans
    ///                            (may be empty)
    /// @param springControlPlanes Spring-managed control-plane beans
    ///                            (may be empty)
    /// @return the registry
    @Bean
    public MdSbePluginRegistry mdSbePluginRegistry(
            @Autowired(required = false) final List<MdSbeFormatPlugin> springFormatPlugins,
            @Autowired(required = false) final List<MdSbeControlPlane> springControlPlanes) {
        final List<MdSbeFormatPlugin> formatPlugins = springFormatPlugins == null
                ? Collections.emptyList()
                : springFormatPlugins;
        final List<MdSbeControlPlane> controlPlanes = springControlPlanes == null
                ? Collections.emptyList()
                : springControlPlanes;
        final MdSbePluginRegistry registry = new MdSbePluginRegistry(formatPlugins, controlPlanes);
        registry.start();
        return registry;
    }

    /// The dispatcher that the matching layer's
    /// `MatchingEventListener` slot is set to (via
    /// `MatchingConfiguration` wiring). When the SBE-MD subsystem is
    /// disabled (no `@ConditionalOnProperty` match), this bean does
    /// not exist and `MatchingConfiguration` keeps `no-op MatchingEventListener`.
    ///
    /// @param registry the plugin registry
    /// @return the dispatcher backed by the registry
    @Bean
    public MdSbeEventDispatcher mdSbeEventDispatcher(final MdSbePluginRegistry registry) {
        return new MdSbeEventDispatcher(registry);
    }

    /// Actuator `md.sbe.plugins` info contributor — mirrors F-038's
    /// `md.fix.plugins` so operators see one consistent shape across
    /// both wire-format subsystems.
    ///
    /// @param registry the plugin registry
    /// @return the contributor
    @Bean
    public MdSbePluginsInfoContributor mdSbePluginsInfoContributor(final MdSbePluginRegistry registry) {
        return new MdSbePluginsInfoContributor(registry);
    }

    /// Opens an Aeron `ExclusivePublication` on the default plugin's
    /// live **A** stream. Always present when the default plugin is
    /// enabled. Destroyed via Spring's `destroyMethod`.
    ///
    /// @param aeronClient Aeron client (required)
    /// @param properties  bound SBE configuration
    /// @return the A-stream publication
    @Bean(name = "mdSbeLiveChannelAPublication", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin",
            name = "enabled", havingValue = "true", matchIfMissing = true)
    public ExclusivePublication mdSbeLiveChannelAPublication(
            final Aeron aeronClient, final MdSbeProperties properties) {
        final MdSbeProperties.DefaultPlugin.Channels channels = properties.defaultPlugin().channels();
        return aeronClient.addExclusivePublication(channels.liveA(), channels.liveAStreamId());
    }

    /// Opens an Aeron `ExclusivePublication` on the default plugin's
    /// live **B** stream. **Conditional** on `live-b` being configured
    /// (non-empty `market.md-sbe.default-plugin.channels.live-b`).
    /// Phase 2 enables A/B by configuring both A and B; Phase 1
    /// deployments and tests can omit B and run single-pub.
    ///
    /// @param aeronClient Aeron client (required)
    /// @param properties  bound SBE configuration
    /// @return the B-stream publication (only when live-b URI is set)
    @Bean(name = "mdSbeLiveChannelBPublication", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.channels",
            name = "live-b")
    public ExclusivePublication mdSbeLiveChannelBPublication(
            final Aeron aeronClient, final MdSbeProperties properties) {
        final MdSbeProperties.DefaultPlugin.Channels channels = properties.defaultPlugin().channels();
        return aeronClient.addExclusivePublication(channels.liveB(), channels.liveBStreamId());
    }

    /// Wraps the live A (and optionally B) publications in an
    /// {@link AeronChannelBinding} for the SbeDefaultPlugin to consume.
    /// When B is configured the binding publishes to both per Rule
    /// AB-3 (single encode, dual offer); when B is absent the binding
    /// runs single-pub (Phase 1 backward-compat).
    ///
    /// @param publicationA the A-stream publication
    /// @param publicationB the B-stream publication (may be null if
    ///                     live-b is not configured)
    /// @return the channel binding
    @Bean(name = "mdSbeLiveChannelBinding", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin",
            name = "enabled", havingValue = "true", matchIfMissing = true)
    public MdSbeChannelBinding mdSbeLiveChannelBinding(
            @Autowired
            @Qualifier("mdSbeLiveChannelAPublication")
            final ExclusivePublication publicationA,
            @Autowired(required = false)
            @Qualifier("mdSbeLiveChannelBPublication")
            final @Nullable ExclusivePublication publicationB) {
        if (publicationB == null) {
            return new AeronChannelBinding("live",
                    MdSbeTransportKind.AERON_MULTICAST, publicationA);
        }
        return new AeronChannelBinding("live",
                MdSbeTransportKind.AERON_MULTICAST, publicationA, publicationB);
    }

    /// T-0099 N3 — retransmission ring buffer bean.
    ///
    /// Sized at `market.md-sbe.default-plugin.retransmission.buffer-events`
    /// slots (default 100 000). Each slot holds one published event's
    /// bytes in a shared byte arena. Set the slot count to 0 to disable
    /// retransmission storage entirely (Phase 1 mode); when disabled,
    /// this bean does not exist and `SbeDefaultPlugin` is constructed
    /// without a store collaborator (`null`), so the matching hot path
    /// runs publish-only with no retransmission append cost.
    ///
    /// @param properties bound SBE configuration
    /// @return the retransmission store, or null if disabled
    @Bean(name = "mdSbeRetransmissionStore")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.retransmission",
            name = "buffer-events", matchIfMissing = false)
    public @Nullable RingBufferRetransmissionStore mdSbeRetransmissionStore(
            final MdSbeProperties properties) {
        final MdSbeProperties.DefaultPlugin.Retransmission rt =
                properties.defaultPlugin().retransmission();
        if (rt.bufferEvents() <= 0) {
            return null;
        }
        final int arenaBytes = rt.arenaBytes() > 0
                ? rt.arenaBytes()
                : rt.bufferEvents() * 256;
        return new RingBufferRetransmissionStore(rt.bufferEvents(), arenaBytes);
    }

    /// T-0099 N5 — Aeron publication for the snapshot channel. Conditional
    /// on `market.md-sbe.default-plugin.channels.snapshot` being non-empty;
    /// when absent, the snapshot channel + refresher beans are also absent
    /// and the plugin runs without periodic snapshot refresh.
    ///
    /// @param aeronClient Aeron client (required)
    /// @param properties  bound SBE configuration
    /// @return the snapshot-stream publication
    @Bean(name = "mdSbeSnapshotChannelPublication", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.channels",
            name = "snapshot")
    public ExclusivePublication mdSbeSnapshotChannelPublication(
            final Aeron aeronClient, final MdSbeProperties properties) {
        final MdSbeProperties.DefaultPlugin.Channels channels = properties.defaultPlugin().channels();
        return aeronClient.addExclusivePublication(channels.snapshot(), channels.snapshotStreamId());
    }

    /// T-0099 N5 — channel binding for the snapshot stream.
    ///
    /// @param publication the snapshot-stream publication
    /// @return the channel binding
    @Bean(name = "mdSbeSnapshotChannelBinding", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.channels",
            name = "snapshot")
    public MdSbeChannelBinding mdSbeSnapshotChannelBinding(
            @Autowired
            @Qualifier("mdSbeSnapshotChannelPublication")
            final ExclusivePublication publication) {
        return new AeronChannelBinding("snapshot",
                MdSbeTransportKind.AERON_MULTICAST, publication);
    }

    /// T-0099 N5 — retransmission ring buffer for the snapshot channel.
    /// Mirrors `mdSbeRetransmissionStore` for the periodic snapshot path.
    /// Set `buffer-events` to 0 to disable snapshot-channel retransmission
    /// (live-channel retransmission is independent).
    ///
    /// @param properties bound SBE configuration
    /// @return the snapshot retransmission store, or null if disabled
    @Bean(name = "mdSbeSnapshotRetransmissionStore")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.snapshot.retransmission",
            name = "buffer-events", matchIfMissing = false)
    public @Nullable RingBufferRetransmissionStore mdSbeSnapshotRetransmissionStore(
            final MdSbeProperties properties) {
        final MdSbeProperties.DefaultPlugin.Retransmission rt =
                properties.defaultPlugin().snapshot().retransmission();
        if (rt.bufferEvents() <= 0) {
            return null;
        }
        final int arenaBytes = rt.arenaBytes() > 0
                ? rt.arenaBytes()
                : rt.bufferEvents() * 512;
        return new RingBufferRetransmissionStore(rt.bufferEvents(), arenaBytes);
    }

    /// In-tree default {@link SbeDefaultPlugin} bean. Built only when
    /// `market.md-sbe.default-plugin.enabled=true` (the default when the
    /// subsystem is enabled). When this bean exists,
    /// {@link #mdSbePluginRegistry} picks it up via Spring autowiring.
    ///
    /// Deployments that ship a third-party default plugin set
    /// `market.md-sbe.default-plugin.enabled=false`; ServiceLoader still
    /// discovers external plugins.
    ///
    /// When a `RingBufferRetransmissionStore` bean is available, the
    /// plugin is constructed with it; the matching thread's publish
    /// path then also appends each event to the store for the TCP
    /// retransmission service (T-0099 N4) to read from.
    ///
    /// When a `mdSbeSnapshotChannelBinding` bean is present (T-0099 N5),
    /// the plugin is also wired with the snapshot channel + optional
    /// snapshot retransmission store; the `SnapshotRefresher` bean (if
    /// configured) calls `onSnapshotRefresh` on its own thread.
    ///
    /// @param properties bound SBE configuration (encode buffer size)
    /// @param liveChannel the live channel binding
    /// @param retransmissionStore optional live-channel retransmission store
    /// @param snapshotChannel optional snapshot channel binding
    /// @param snapshotRetransmissionStore optional snapshot-channel
    ///                                    retransmission store
    /// @return the default plugin instance
    @Bean
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin",
            name = "enabled", havingValue = "true", matchIfMissing = true)
    public SbeDefaultPlugin sbeDefaultPlugin(
            final MdSbeProperties properties,
            @Autowired
            @Qualifier("mdSbeLiveChannelBinding")
            final @Nullable MdSbeChannelBinding liveChannel,
            @Autowired(required = false)
            @Qualifier("mdSbeRetransmissionStore")
            final @Nullable RingBufferRetransmissionStore retransmissionStore,
            @Autowired(required = false)
            @Qualifier("mdSbeSnapshotChannelBinding")
            final @Nullable MdSbeChannelBinding snapshotChannel,
            @Autowired(required = false)
            @Qualifier("mdSbeSnapshotRetransmissionStore")
            final @Nullable RingBufferRetransmissionStore snapshotRetransmissionStore) {
        if (liveChannel == null) {
            throw new IllegalStateException(
                    "mdSbeLiveChannelBinding bean missing; "
                    + "SbeDefaultPlugin requires a configured live channel.");
        }
        return new SbeDefaultPlugin(liveChannel,
                properties.defaultPlugin().encode().bufferBytes(),
                retransmissionStore, snapshotChannel, snapshotRetransmissionStore);
    }

    /// T-0104 — adapter that turns the venue's `DepthCacheStore` (Feature 026's
    /// per-instrument depth cache) into a {@link MdSbeSnapshotProvider} for the
    /// control plane. The {@link FixControlPlane} consumes it via
    /// `@Autowired(required = false)`; when no `DepthCacheStore` bean exists
    /// (e.g. tests with no MD primary), this bean is absent and the control
    /// plane falls back to its `(id) -> null` stub.
    ///
    /// The flyweight is sized to the configured market-data depth (or 10
    /// when no override is present). The adapter is **not thread-safe** —
    /// production wiring relies on the FIX session thread invoking
    /// `deliverSnapshot` serially. The T-0099 N5 periodic-refresh service
    /// uses its own adapter instance on a dedicated thread.
    ///
    /// @param store the per-instrument depth cache (required)
    /// @param props market properties — used to size the flyweight to the
    ///              configured depth
    /// @return the snapshot provider
    @Bean
    public MdSbeSnapshotProvider depthCacheSnapshotProvider(
            final DepthCacheStore store,
            final MarketProperties props) {
        final int depth = props.marketData() != null ? props.marketData().depth() : 10;
        return new DepthCacheSnapshotProvider(store, depth);
    }

    /// M6 — F-037 in-tree default {@link MdSbeControlPlane}: the FIX
    /// control plane. Active when
    /// `market.md-sbe.control-plane.type=FIX` (default when the
    /// subsystem is enabled). Reuses the venue's firm/session model
    /// for entitlement (via the {@link FixControlPlane.Entitlements}
    /// adapter).
    ///
    /// In Phase 1 MVP wiring, this bean ships **without** a real QFJ
    /// acceptor — production wiring of the acceptor is a follow-up.
    /// The control plane is invocable programmatically (tests + future
    /// admin tooling); the M6 deliverable is the contract + state.
    ///
    /// {@link FixControlPlane.Entitlements#ALLOW_ALL} is the default until a real
    /// `MembershipService` bridge bean is registered.
    ///
    /// @param registry        the plugin registry
    /// @param entitlements    authorisation adapter (defaults to ALLOW_ALL)
    /// @param snapshotProvider snapshot adapter (no-op stub until
    ///                         Feature-026-cache adapter lands)
    /// @return the FIX control plane
    @Bean
    @ConditionalOnProperty(prefix = "market.md-sbe.control-plane",
            name = "type", havingValue = "FIX", matchIfMissing = true)
    public FixControlPlane fixControlPlane(
            final MdSbePluginRegistry registry,
            @Autowired(required = false) final FixControlPlane.Entitlements entitlements,
            @Autowired(required = false) final MdSbeSnapshotProvider snapshotProvider) {
        final FixControlPlane.Entitlements ent = entitlements == null
                ? FixControlPlane.Entitlements.ALLOW_ALL
                : entitlements;
        final MdSbeSnapshotProvider snap = snapshotProvider == null
                ? (instId) -> null
                : snapshotProvider;
        return new FixControlPlane(registry, ent, snap);
    }

    /// T-0103 — `MembershipService`-backed
    /// {@link FixControlPlane.Entitlements} adapter. Active whenever a
    /// `MembershipService` bean is in the context (production wiring +
    /// any integration test that boots the membership layer). The
    /// `fixControlPlane` bean's `@Autowired(required = false)` picks it
    /// up automatically; tests that omit `MembershipService` fall back
    /// to {@link FixControlPlane.Entitlements#ALLOW_ALL}.
    ///
    /// @param membership the membership service
    /// @return the entitlements adapter
    @Bean
    @ConditionalOnBean(MembershipService.class)
    public FixControlPlane.Entitlements membershipServiceEntitlements(
            final MembershipService membership) {
        return new MembershipServiceEntitlements(membership);
    }

    /// T-0101 — QFJ-FIX acceptor for the SBE MD control plane.
    ///
    /// Active when `market.md-sbe.control-plane.type=FIX` (same gate as
    /// the `FixControlPlane` bean — both are needed to serve subscribers
    /// over the wire). Started lazily via the `initMethod`/`destroyMethod`
    /// Spring lifecycle hooks so the QFJ acceptor binds its port only
    /// after every required dependency is constructed and stops cleanly
    /// on context teardown.
    ///
    /// The acceptor reads the venue's depth cache for symbol → instrument
    /// resolution (matches the F-026 acceptor's behavior so operators see
    /// identical UX on both ports) and delegates every authorisation /
    /// channel-resolution decision to {@link FixControlPlane}.
    ///
    /// @param fixControlPlane the in-tree control plane bean
    /// @param depthCacheStore symbol-resolution backing store
    /// @param props           MD-SBE configuration tree
    /// @return the acceptor; Spring calls `start` on init and `stop` on
    ///         context destroy
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(prefix = "market.md-sbe.control-plane",
            name = "type", havingValue = "FIX", matchIfMissing = true)
    public MdSbeFixControlPlaneAcceptor mdSbeFixControlPlaneAcceptor(
            final FixControlPlane fixControlPlane,
            final DepthCacheStore depthCacheStore,
            final MdSbeProperties props) {
        final MdSbeProperties.ControlPlane.Fix fix = props.controlPlane().fix();
        return new MdSbeFixControlPlaneAcceptor(
                fixControlPlane,
                depthCacheStore,
                fix.port(),
                fix.retransmissionPort(),
                fix.sessions().stream()
                        .map(s -> new MdSbeFixControlPlaneAcceptor.SessionEntry(
                                s.senderCompId(), s.targetCompId()))
                        .toList());
    }

    /// T-0099 N5 — periodic snapshot refresh service.
    ///
    /// Conditional on the snapshot channel being configured (which
    /// already gates the snapshot channel binding bean). Iterates every
    /// instrument in `DepthCacheStore` on its own dedicated thread every
    /// `snapshot.refresh-interval-seconds` (default 30 s).
    ///
    /// Wires a **dedicated** `DepthCacheSnapshotProvider` instance — not
    /// the shared bean — so the QFJ-thread control-plane path and the
    /// refresh-thread path each have their own non-thread-safe flyweight
    /// per the adapter's contract.
    ///
    /// @param plugin     the SBE default plugin (consumes `onSnapshotRefresh`)
    /// @param store      the depth cache (instrument list + snapshot source)
    /// @param props      market properties — used to size the flyweight
    /// @param properties bound SBE configuration (refresh interval)
    /// @return the snapshot refresher
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.channels",
            name = "snapshot")
    public SnapshotRefresher snapshotRefresher(
            final SbeDefaultPlugin plugin,
            final DepthCacheStore store,
            final MarketProperties props,
            final MdSbeProperties properties) {
        final int depth = props.marketData() != null ? props.marketData().depth() : 10;
        final DepthCacheSnapshotProvider refresherProvider =
                new DepthCacheSnapshotProvider(store, depth);
        final Duration interval = Duration.ofSeconds(
                properties.defaultPlugin().snapshot().refreshIntervalSeconds());
        return new SnapshotRefresher(plugin, refresherProvider,
                store.instrumentIds(), interval);
    }
}
