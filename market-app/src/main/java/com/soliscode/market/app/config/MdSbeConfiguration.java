/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.marketdata.ClusterFeedSequence;
import com.soliscode.market.marketdata.DepthCacheSnapshotProvider;
import com.soliscode.market.marketdata.DepthCacheStore;
import com.soliscode.market.marketdata.sbe.AeronChannelBinding;
import com.soliscode.market.marketdata.sbe.ClusterLineChannelBinding;
import com.soliscode.market.marketdata.sbe.FixControlPlane;
import com.soliscode.market.marketdata.sbe.GatedChannelBinding;
import com.soliscode.market.marketdata.sbe.MdSbeArtioFixControlPlaneAcceptor;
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
import com.soliscode.market.session.SessionOutboundWriter;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.driver.MediaDriver;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.LibraryConnectHandler;
import uk.co.real_logic.artio.library.SessionAcquireHandler;
import uk.co.real_logic.artio.library.SessionExistsHandler;
import uk.co.real_logic.artio.validation.MessageValidationStrategy;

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
@Import(AeronClientGuardConfiguration.class)
@EnableConfigurationProperties(MdSbeProperties.class)
@ConditionalOnProperty(prefix = "market.md-sbe", name = "enabled", havingValue = "true")
public class MdSbeConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(MdSbeConfiguration.class);

    /// Distinct Aeron stream IDs for the control-plane engine + library
    /// pair so they don't collide with the F-038 MD engine's default
    /// streams (1/2). Values 11/12 are arbitrary but unused elsewhere in
    /// the venue.
    private static final int CONTROL_PLANE_INBOUND_STREAM_ID = 11;
    private static final int CONTROL_PLANE_OUTBOUND_STREAM_ID = 12;
    /// T-0266: whether this is a market-data process of a scaled-out layer.
    private static final String SLOTS = "'${market.market-data.slots.process:}' != ''";
    /// T-0266: whether it is not.
    private static final String NOT_SLOTS = "'${market.market-data.slots.process:}' == ''";
    /// T-0266: the stream ids between two shards' lines.
    private static final int LINE_STREAM_STRIDE = 100;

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

    /// T-0232 — the Aeron client the SBE feed publishes through, on the venue's embedded media
    /// driver. Created only when the process has no Aeron client already (the Topology C relay
    /// process has its own). Before this the feed's publications needed an `Aeron` bean that
    /// only the relay profile declared, so `market.md-sbe.enabled=true` failed to start in any
    /// other process.
    ///
    /// @param mediaDriver the venue's embedded media driver
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @return the connected client
    @Bean(name = "mdSbeAeronClient", destroyMethod = "close")
    @ConditionalOnMissingBean(Aeron.class)
    @ConditionalOnBean(MediaDriver.class)
    public Aeron mdSbeAeronClient(final MediaDriver mediaDriver, final AeronClientTerminationGuard guard) {
        final Aeron.Context ctx = new Aeron.Context().aeronDirectoryName(mediaDriver.aeronDirectoryName());
        guard.protect(ctx, "md-sbe", 0L);
        return Aeron.connect(ctx);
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
    @ConditionalOnExpression(NOT_SLOTS)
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
    @ConditionalOnExpression(NOT_SLOTS)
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
    @ConditionalOnExpression(NOT_SLOTS)
    public MdSbeChannelBinding mdSbeLiveChannelBinding(
            @Autowired
            @Qualifier("mdSbeLiveChannelAPublication")
            final ExclusivePublication publicationA,
            @Autowired(required = false)
            @Qualifier("mdSbeLiveChannelBPublication")
            final @Nullable ExclusivePublication publicationB) {
        // T-0232: the kind follows the channel (it used to say multicast for an IPC channel too).
        final MdSbeTransportKind kind = AeronChannelBinding.kindOf(publicationA.channel());
        if (publicationB == null) {
            return new AeronChannelBinding("live", kind, publicationA);
        }
        return new AeronChannelBinding("live", kind, publicationA, publicationB);
    }

    /// T-0266 — the live channel of a market-data process of a scaled-out layer
    /// (`market.market-data.slots.*`), whose market data comes from the matching cluster: each
    /// shard is a channel of its own, its line A on `live-a`'s URI and line B on `live-b`'s, with
    /// stream ids `live-a-stream-id + 100 × shard` and `live-b-stream-id + 100 × shard`. The
    /// process publishes the line of its slot, if any ([MarketDataSlotControl]), and numbers each
    /// message by the market-data number of the cluster record it comes from, as every other
    /// process does.
    ///
    /// The lines are opened on the process's Aeron client, or, with an external media driver (no
    /// embedded one, so no such client), on a client of the line binding's own, closed with it.
    ///
    /// @param aeronClients the process's Aeron client, if it has one
    /// @param artio the Artio settings (the external driver's directory)
    /// @param guard stops the process in an orderly way if the binding's own client terminates
    /// @param properties bound SBE configuration
    /// @param sequence the cluster record being delivered
    /// @param environment the venue's configuration (the shard count)
    /// @return the channel binding, publishing no line until the process holds a slot
    @Bean(name = "mdSbeLiveChannelBinding", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin",
            name = "enabled", havingValue = "true", matchIfMissing = true)
    @ConditionalOnExpression(SLOTS)
    public ClusterLineChannelBinding mdSbeClusterLiveChannelBinding(final ObjectProvider<Aeron> aeronClients,
            final ArtioProperties artio, final AeronClientTerminationGuard guard, final MdSbeProperties properties,
            final ClusterFeedSequence sequence, final Environment environment) {
        final Aeron existing = aeronClients.getIfAvailable();
        final Aeron aeronClient;
        final @Nullable AutoCloseable owned;
        if (existing != null) {
            aeronClient = existing;
            owned = null;
        } else {
            final Aeron.Context ctx = new Aeron.Context().aeronDirectoryName(artio.aeronDirectory());
            guard.protect(ctx, "md-sbe-lines", 0L);
            aeronClient = Aeron.connect(ctx);
            owned = aeronClient;
        }
        final MdSbeProperties.DefaultPlugin.Channels channels = properties.defaultPlugin().channels();
        if (channels.liveB() == null || channels.liveB().isBlank()) {
            throw new IllegalStateException("market.market-data.slots needs market.md-sbe.default-plugin.channels."
                    + "live-b: the holders of slots 0 and 1 publish lines A and B");
        }
        final int shards = environment.getProperty("market.transport.matching-channel.cluster.shards",
                Integer.class, 1);
        final List<String> endpoints = new ArrayList<>();
        for (int shard = 0; shard < shards; shard++) {
            endpoints.add(channels.liveA() + ";stream=" + (channels.liveAStreamId() + LINE_STREAM_STRIDE * shard));
            endpoints.add(channels.liveB() + ";stream=" + (channels.liveBStreamId() + LINE_STREAM_STRIDE * shard));
        }
        return new ClusterLineChannelBinding("live", AeronChannelBinding.kindOf(channels.liveA()), sequence, shards,
                (shard, line) -> line == ClusterLineChannelBinding.Line.A
                        ? aeronClient.addExclusivePublication(channels.liveA(),
                                channels.liveAStreamId() + LINE_STREAM_STRIDE * shard)
                        : aeronClient.addExclusivePublication(channels.liveB(),
                                channels.liveBStreamId() + LINE_STREAM_STRIDE * shard),
                endpoints, owned);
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
    @ConditionalOnExpression(NOT_SLOTS)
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
    /// T-0266: in a market-data process of a scaled-out layer, only the holder of line A publishes
    /// it, so that the channel has one publisher.
    ///
    /// @param publication the snapshot-stream publication
    /// @param lines the live channel's lines, in such a process
    /// @return the channel binding
    @Bean(name = "mdSbeSnapshotChannelBinding")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.channels",
            name = "snapshot")
    public MdSbeChannelBinding mdSbeSnapshotChannelBinding(
            @Autowired
            @Qualifier("mdSbeSnapshotChannelPublication")
            final ExclusivePublication publication,
            final ObjectProvider<ClusterLineChannelBinding> lines) {
        final AeronChannelBinding binding = new AeronChannelBinding("snapshot",
                AeronChannelBinding.kindOf(publication.channel()), publication);
        final ClusterLineChannelBinding live = lines.getIfAvailable();
        if (live == null) {
            return binding;
        }
        return new GatedChannelBinding(binding, () -> live.line() == ClusterLineChannelBinding.Line.A);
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
    /// @param marketData market data properties — used to size the flyweight to the
    ///              configured depth
    /// @return the snapshot provider
    @Bean
    public MdSbeSnapshotProvider depthCacheSnapshotProvider(
            final DepthCacheStore store,
            final MarketDataProperties marketData) {
        final int depth = marketData.depth() > 0 ? marketData.depth() : 10;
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
            final ObjectProvider<MdSbePluginRegistry> registry,
            @Autowired(required = false) final FixControlPlane.Entitlements entitlements,
            @Autowired(required = false) final MdSbeSnapshotProvider snapshotProvider) {
        final FixControlPlane.Entitlements ent = entitlements == null
                ? FixControlPlane.Entitlements.ALLOW_ALL
                : entitlements;
        final MdSbeSnapshotProvider snap = snapshotProvider == null
                ? (instId) -> null
                : snapshotProvider;
        // T-0232: the registry is built from every control plane, this one included, so it is
        // looked up when a request arrives, not injected (that was a circular reference, and the
        // feed could not start).
        return new FixControlPlane(() -> registry.getObject().formatPlugins(), ent, snap);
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

    /// T-0122 — Artio-FIX acceptor for the SBE MD control plane.
    ///
    /// Replaces the QFJ-based `ThreadedSocketAcceptor` shipped with T-0101.
    /// Active when `market.md-sbe.control-plane.type=FIX` (same gate as
    /// the `FixControlPlane` bean — both are needed to serve subscribers
    /// over the wire). The bean itself is just the `SessionHandler` — the
    /// dedicated control-plane {@link FixEngine} and {@link FixLibrary}
    /// bind the port and pump messages; see [#mdSbeControlPlaneFixEngine]
    /// + [#mdSbeControlPlaneFixLibrary].
    ///
    /// The acceptor reads the venue's depth cache for symbol → instrument
    /// resolution (matches the F-026 acceptor's behaviour so operators see
    /// identical UX on both ports) and delegates every authorisation /
    /// channel-resolution decision to {@link FixControlPlane}.
    ///
    /// @param fixControlPlane the in-tree control plane bean
    /// @param depthCacheStore symbol-resolution backing store
    /// @param props           MD-SBE configuration tree
    /// @param instrumentService Feature 041 RD-4: where a request's `SecurityID (48)` is looked up
    /// @return the acceptor
    @Bean
    @ConditionalOnProperty(prefix = "market.md-sbe.control-plane",
            name = "type", havingValue = "FIX", matchIfMissing = true)
    public MdSbeArtioFixControlPlaneAcceptor mdSbeFixControlPlaneAcceptor(
            final FixControlPlane fixControlPlane,
            final DepthCacheStore depthCacheStore,
            final MdSbeProperties props,
            final ObjectProvider<InstrumentService> instrumentService) {
        final MdSbeProperties.ControlPlane.Fix fix = props.controlPlane().fix();
        return new MdSbeArtioFixControlPlaneAcceptor(fixControlPlane, depthCacheStore, fix.retransmissionPort(),
                LockedArtioFrameSender.INSTANCE, instrumentService.getIfAvailable());
    }

    /// T-0122 — dedicated Artio {@link FixEngine} for the SBE MD control
    /// plane. Bound to `market.md-sbe.control-plane.fix.port` (default
    /// 9580). A separate engine instance is required because
    /// {@link EngineConfiguration#bindTo} owns one host+port per engine;
    /// the F-038 MD engine binds the MD acceptor port and cannot also
    /// listen on the control-plane port.
    ///
    /// The engine shares the venue's {@link MediaDriver} and Aeron
    /// directory with the F-038 MD engine; distinct inbound/outbound
    /// library Aeron stream IDs and a dedicated monitoring file directory
    /// prevent collisions between the two co-resident Artio runtimes.
    ///
    /// @param mediaDriver the venue's embedded media driver (required)
    /// @param artioProperties the Artio infrastructure tree (for bind host)
    /// @param mdSbeProperties the SBE configuration tree (for the port)
    /// @param tempArtifacts registry for on-close cleanup of engine temp files (T-0155)
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param inboundStream T-0266: `market.md-sbe.control-plane.inbound-library-stream` (default 11),
    ///        so that two market-data processes on one media driver do not share the engine's streams
    /// @param outboundStream T-0266: `market.md-sbe.control-plane.outbound-library-stream` (default 12)
    /// @param boundPorts T-0439: where the engine's port is recorded before it binds, so that the binary
    ///        order-entry port can be checked against it
    /// @return the engine
    @Bean(name = "mdSbeControlPlaneFixEngine", destroyMethod = "")
    @ConditionalOnBean(MediaDriver.class)
    @ConditionalOnProperty(prefix = "market.md-sbe.control-plane",
            name = "type", havingValue = "FIX", matchIfMissing = true)
    public FixEngine mdSbeControlPlaneFixEngine(
            final MediaDriver mediaDriver,
            final ArtioProperties artioProperties,
            final MdSbeProperties mdSbeProperties,
            final ArtioTempArtifacts tempArtifacts,
            final AeronClientTerminationGuard guard,
            final @Value("${market.md-sbe.control-plane.inbound-library-stream:"
                    + CONTROL_PLANE_INBOUND_STREAM_ID + "}") int inboundStream,
            final @Value("${market.md-sbe.control-plane.outbound-library-stream:"
                    + CONTROL_PLANE_OUTBOUND_STREAM_ID + "}") int outboundStream,
            final BoundPorts boundPorts) {
        final Path logDir = tempArtifacts.newPath("artio-engine-cp");
        logDir.toFile().mkdirs();
        final int port = mdSbeProperties.controlPlane().fix().port();
        boundPorts.planned(BoundPorts.MD_SBE_CONTROL_PLANE, port);
        final EngineConfiguration cfg = new EngineConfiguration()
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(logDir.toString())
                .deleteLogFileDirOnStart(true)
                .logInboundMessages(false)
                .logOutboundMessages(false)
                .lookupDefaultAcceptorfixDictionary(true)
                .messageValidationStrategy(MessageValidationStrategy.none())
                .printStartupWarnings(false)
                .monitoringFile(tempArtifacts.newPath("artio-engine-cp-monitoring").toString())
                .inboundLibraryStream(inboundStream)
                .outboundLibraryStream(outboundStream)
                .bindTo(artioProperties.engine().acceptorBindHost(), port);
        cfg.aeronContext().aeronDirectoryName(mediaDriver.aeronDirectoryName());
        // T-0295: an engine that waits too long to close says so.
        cfg.archiverIdleStrategy(new ArchiverStallReporter("md-sbe-control-plane-engine",
                () -> cfg.aeronContext().aeronDirectoryName()));
        // T-0295: not while another engine's publications are still on its library streams.
        DriverCounters.awaitStreamsFree("md-sbe-control-plane-engine", cfg);
        guard.protect(cfg, "md-sbe-control-plane-engine");
        final FixEngine engine = FixEngine.launch(cfg);
        LOG.info("SBE control-plane Artio FixEngine launched: port={} logDir={}", port, logDir);
        return engine;
    }

    /// T-0122 — {@link SessionAcquireHandler} for the SBE control-plane
    /// library. Every acquired session is handed the singleton
    /// {@link MdSbeArtioFixControlPlaneAcceptor} bean as its handler.
    ///
    /// @param acceptor the control-plane acceptor bean
    /// @return the session-acquire handler
    @Bean
    @ConditionalOnBean(name = "mdSbeControlPlaneFixEngine")
    public SessionAcquireHandler mdSbeControlPlaneSessionAcquireHandler(
            final MdSbeArtioFixControlPlaneAcceptor acceptor) {
        return (session, acquiredInfo) -> {
            LOG.info("SBE control-plane session acquired: id={} compId={}/{}",
                    session.id(), session.compositeKey().localCompId(),
                    session.compositeKey().remoteCompId());
            return acceptor;
        };
    }

    /// T-0122 — {@link FixLibrary} connected to the control-plane engine.
    /// Mirrors `MdArtioLibraryConfiguration.mdArtioFixLibrary`: a
    /// `SessionExistsHandler` immediately issues `requestSession` so each
    /// inbound Logon lands at this library.
    ///
    /// @param engine               the control-plane engine
    /// @param acquireHandler       session-acquire handler bean
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @param tempArtifacts where the library's monitoring file goes, removed on close (T-0262)
    /// @param inboundStream T-0266: the engine's inbound library stream
    /// @param outboundStream T-0266: its outbound library stream
    /// @return the connected library
    @Bean(name = "mdSbeControlPlaneFixLibrary", destroyMethod = "")
    @ConditionalOnBean(name = "mdSbeControlPlaneFixEngine")
    public FixLibrary mdSbeControlPlaneFixLibrary(
            @Qualifier("mdSbeControlPlaneFixEngine") final FixEngine engine,
            @Qualifier("mdSbeControlPlaneSessionAcquireHandler")
            final SessionAcquireHandler acquireHandler,
            final AeronClientTerminationGuard guard,
            final ArtioTempArtifacts tempArtifacts,
            final @Value("${market.md-sbe.control-plane.inbound-library-stream:"
                    + CONTROL_PLANE_INBOUND_STREAM_ID + "}") int inboundStream,
            final @Value("${market.md-sbe.control-plane.outbound-library-stream:"
                    + CONTROL_PLANE_OUTBOUND_STREAM_ID + "}") int outboundStream) {
        final FixLibrary[] libRef = new FixLibrary[1];
        final SessionExistsHandler existsHandler =
                (lib, sessionId, localCompId, localSubId, localLocId,
                        remoteCompId, remoteSubId, remoteLocId,
                        usernamePassword, logonReceivedSequenceNumber) -> {
                    LOG.info("SBE control-plane session exists at engine: id={} "
                            + "localCompId={} remoteCompId={}",
                            sessionId, localCompId, remoteCompId);
                    final FixLibrary current = libRef[0];
                    if (current != null) {
                        current.requestSession(
                                sessionId,
                                FixLibrary.NO_MESSAGE_REPLAY,
                                FixLibrary.NO_MESSAGE_REPLAY,
                                5_000L);
                    }
                };
        final LibraryConfiguration cfg = new LibraryConfiguration();
        // T-0262: not Artio's default `fix-library-<id>`, which is never removed.
        cfg.monitoringFile(tempArtifacts.newMonitoringFile("artio-library-cp"));
        cfg.inboundLibraryStream(inboundStream);
        cfg.outboundLibraryStream(outboundStream);
        cfg.libraryAeronChannels(List.of("aeron:ipc"))
                .sessionAcquireHandler(acquireHandler)
                .sessionExistsHandler(existsHandler)
                .libraryConnectHandler(new LibraryConnectHandler() {
                    @Override
                    public void onConnect(final FixLibrary library) {
                        LOG.info("SBE control-plane FixLibrary connected: libraryId={}",
                                library.libraryId());
                    }

                    @Override
                    public void onDisconnect(final FixLibrary library) {
                        LOG.info("SBE control-plane FixLibrary disconnected: libraryId={}",
                                library.libraryId());
                    }
                });
        cfg.aeronContext().aeronDirectoryName(
                engine.configuration().aeronContext().aeronDirectoryName());
        guard.protect(cfg, "md-sbe-control-plane-library");
        final FixLibrary library = FixLibrary.connect(cfg);
        libRef[0] = library;
        LOG.info("SBE control-plane FixLibrary launched: libraryId={}", library.libraryId());
        return library;
    }

    /// T-0122 — background poller driving `library.poll(...)` for the
    /// control-plane library. Same pattern as
    /// `MdArtioLibraryConfiguration.LibraryPoller`.
    ///
    /// @param library the control-plane library
    /// @param guard stops the process in an orderly way if this Aeron client terminates (T-0225)
    /// @return the running poller
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnBean(name = "mdSbeControlPlaneFixLibrary")
    public ControlPlaneLibraryPoller mdSbeControlPlaneFixLibraryPoller(
            @Qualifier("mdSbeControlPlaneFixLibrary") final FixLibrary library,
            final AeronClientTerminationGuard guard) {
        return new ControlPlaneLibraryPoller(library, guard);
    }

    /// Background-thread driver for `library.poll(int)` on the control-plane
    /// library. Lifecycle-managed via Spring's `initMethod`/`destroyMethod`.
    public static final class ControlPlaneLibraryPoller {

        private static final int POLL_FRAGMENT_LIMIT = 10;
        private static final long IDLE_PARK_NANOS = 1_000_000L;

        private final FixLibrary library;
        private final AeronClientTerminationGuard guard;
        private final AtomicBoolean running = new AtomicBoolean(false);
        private volatile @Nullable Thread thread;

        ControlPlaneLibraryPoller(final FixLibrary libraryArg, final AeronClientTerminationGuard guardArg) {
            this.library = libraryArg;
            this.guard = guardArg;
        }

        /// Starts the poll thread.
        public void start() {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            thread = new Thread(this::pollLoop, "md-sbe-control-plane-poller");
            thread.setDaemon(true);
            thread.start();
            LOG.info("SBE control-plane library poller started");
        }

        /// Signals the poll thread to stop and waits briefly for it to exit.
        public void stop() {
            running.set(false);
            final Thread t = thread;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(2_000L);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            LOG.info("SBE control-plane library poller stopped");
        }

        private void pollLoop() {
            while (running.get() && !library.isClosed()) {
                if (!pollOnce()) {
                    return;
                }
            }
        }

        /// One turn of the poll loop: polls the library and parks when there was no work.
        ///
        /// @return `false` when the guard has taken a fatal Aeron error and the poller stops
        boolean pollOnce() {
            final int work;
            try {
                work = SessionOutboundWriter.poll(library, POLL_FRAGMENT_LIMIT);
            } catch (final RuntimeException e) {
                // T-0225: a library's Aeron client rethrows its errors to the poller.
                if (guard.onPollFailure("md-sbe-control-plane-library", e)) {
                    return false;
                }
                throw e;
            }
            if (work == 0) {
                LockSupport.parkNanos(IDLE_PARK_NANOS);
            }
            return true;
        }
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
    /// @param marketData market data properties — used to size the flyweight
    /// @param properties bound SBE configuration (refresh interval)
    /// @return the snapshot refresher
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnProperty(prefix = "market.md-sbe.default-plugin.channels",
            name = "snapshot")
    public SnapshotRefresher snapshotRefresher(
            final SbeDefaultPlugin plugin,
            final DepthCacheStore store,
            final MarketDataProperties marketData,
            final MdSbeProperties properties) {
        final int depth = marketData.depth() > 0 ? marketData.depth() : 10;
        final DepthCacheSnapshotProvider refresherProvider =
                new DepthCacheSnapshotProvider(store, depth);
        final Duration interval = Duration.ofSeconds(
                properties.defaultPlugin().snapshot().refreshIntervalSeconds());
        return new SnapshotRefresher(plugin, refresherProvider,
                store.instrumentIds(), interval);
    }
}
