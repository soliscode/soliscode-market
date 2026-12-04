/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.aeron.AeronTransport;
import com.soliscode.market.transport.chronicle.ChronicleQueueTransport;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;
import com.soliscode.market.transport.inprocess.InProcessTransport;

import io.aeron.driver.MediaDriver;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

/// Role-gated source of the session-side matching-transport bean for
/// session-only JVMs (T-0091 Phase B-3, session-side counterpart of
/// [MatchingTransportConfiguration]).
///
/// **Activation**: only when `market.topology=ROLE_DRIVEN` AND the
/// `session-active` profile is active. Mirrors `MatchingTransportConfiguration`'s
/// activation guard so the two configs are mutually exclusive with the
/// topology-bundle configs (`TopologyAConfiguration` / `TopologyBCConfiguration`)
/// at bean-definition registration time.
///
/// **Transport modes** (`market.transport.matching-channel.type`):
///
///   - `IN_PROCESS` (default): in-JVM queues. A session-only JVM with this
///     setting boots but its outbound commands go to a queue nothing reads —
///     useful only as a boot-only smoke. (No matching engine in this JVM.)
///   - `CHRONICLE`: file-mediated IPC via [ChronicleQueueTransport]. The
///     matching JVM's [MatchingTransportConfiguration] in `CHRONICLE` mode
///     wires the matching-engine end of the same queue pair (commands/ +
///     events/) under the same `chronicle-path`.
///   - `AERON` (T-0092): over Aeron, across hosts, with [AeronTransport]; settings under
///     `market.transport.matching-channel.aeron` ([MatchingChannelAeron]). Every session-side JVM
///     publishes to the same commands channel; each subscribes to the events on its own URI
///     (a multi-destination channel, where there are several).
///
/// **Codec**: `SBE` (default) or `TEXT` per `market.codec.type`. Must match
/// the matching JVM's codec — the wire formats are not interchangeable.
@Configuration
@Profile({"session-active", "admin-active"})
@ConditionalOnProperty(name = "market.topology", havingValue = "ROLE_DRIVEN")
public class SessionTransportConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SessionTransportConfiguration.class);

    private final String channelType;
    private final String chroniclePath;
    private final String codecType;

    /// Creates the configuration, capturing the matching-channel transport
    /// and codec settings.
    ///
    /// @param channelTypeArg   IN_PROCESS, CHRONICLE or AERON; default IN_PROCESS
    /// @param chroniclePathArg root dir for Chronicle Queue files in CHRONICLE mode
    /// @param codecTypeArg     SBE or TEXT for the CHRONICLE codec; default SBE
    public SessionTransportConfiguration(
            final @Value("${market.transport.matching-channel.type:IN_PROCESS}") String channelTypeArg,
            final @Value("${market.transport.matching-channel.chronicle-path:}") String chroniclePathArg,
            final @Value("${market.codec.type:SBE}") String codecTypeArg) {
        this.channelType = channelTypeArg;
        this.chroniclePath = chroniclePathArg;
        this.codecType = codecTypeArg;
    }

    /// Codec for `CHRONICLE` mode. Must match the matching JVM's codec.
    ///
    /// @return the matching command/event codec
    @Bean
    public Codec<MatchingCommand, MatchingEvent> codec() {
        if ("TEXT".equalsIgnoreCase(codecType)) {
            LOG.info("Session transport codec: TEXT");
            return new TextCodec();
        }
        LOG.info("Session transport codec: SBE");
        return new SbeCodec();
    }

    /// T-0092 — the matching channel's Aeron client, in `AERON` mode only.
    ///
    /// @param environment the venue's configuration
    /// @param mediaDriver the process's embedded media driver
    /// @param guard stops the process in an orderly way if the client terminates
    /// @return the connected client
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.transport.matching-channel.type", havingValue = "AERON")
    public MatchingChannelAeron matchingChannelAeron(final Environment environment,
            final ObjectProvider<MediaDriver> mediaDriver, final ObjectProvider<AeronClientTerminationGuard> guard) {
        return MatchingChannelAeron.connect(environment, mediaDriver.getIfAvailable(), guard.getIfAvailable(),
                "matching-channel-session");
    }

    /// ADR 041 (T-0092): the connection to the shard's matching cluster, in `CLUSTER` mode.
    ///
    /// @param environment the venue's configuration
    /// @param mediaDriver the process's embedded media driver
    /// @param guard stops the process in an orderly way if the client terminates
    /// @param instruments the instruments, whose `shard` settings route their commands
    /// @return the connected channel
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.transport.matching-channel.type", havingValue = "CLUSTER")
    public MatchingChannelCluster matchingChannelCluster(final Environment environment,
            final ObjectProvider<MediaDriver> mediaDriver, final ObjectProvider<AeronClientTerminationGuard> guard,
            final InstrumentsProperties instruments) {
        return MatchingChannelCluster.connect(environment, mediaDriver.getIfAvailable(), guard.getIfAvailable(),
                "matching-cluster-" + environment.getProperty("spring.profiles.active", "session"),
                shardRoute(instruments));
    }

    /// T-0543 (ADR 056, section 1): `matching.cluster.producer.fenced` is 1 once this process's
    /// producer is fenced in a matching shard (another process of the producer opened a newer epoch,
    /// or a shard's log was restored under a gateway). The process is then stopping.
    ///
    /// @param cluster the connection to the matching shards
    /// @return the binder
    @Bean
    @ConditionalOnProperty(name = "market.transport.matching-channel.type", havingValue = "CLUSTER")
    public MeterBinder matchingClusterProducerMeters(final MatchingChannelCluster cluster) {
        return registry -> Gauge.builder("matching.cluster.producer.fenced", cluster, c -> c.fenced() ? 1 : 0)
                .description("1 once this process's producer is fenced in a matching shard")
                .register(registry);
    }

    /// ADR 041 (T-0092): follows the coordinator's instrument migrations, moving instruments between
    /// the venue's shards ([MigrationFollower]). Only in a session process of a venue with more
    /// than one shard, which the orchestrator gives the etcd endpoints.
    ///
    /// @param cluster the connection to every shard
    /// @param endpoints the orchestrator's etcd endpoints
    /// @param keyPrefix the migration records' prefix
    /// @return the follower, started
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = "market.migration.etcd-endpoints")
    public MigrationFollower migrationFollower(final MatchingChannelCluster cluster,
            final @Value("${market.migration.etcd-endpoints}") String endpoints,
            final @Value("${market.migration.key-prefix:/market/orchestrator/migrations/}") String keyPrefix) {
        return new MigrationFollower(endpoints, keyPrefix, cluster.sharded().orElseThrow(() ->
                new IllegalStateException("market.migration.etcd-endpoints needs more than one matching shard")));
    }

    /// The shard of each configured instrument, by instrument id.
    ///
    /// @param instruments the instruments
    /// @return the route; an instrument not configured is on shard 0
    static int[] shardRoute(final InstrumentsProperties instruments) {
        if (instruments.instruments() == null) {
            return new int[0];
        }
        int max = instruments.instruments().stream().mapToInt(InstrumentsProperties.InstrumentConfig::id).max()
                .orElse(-1);
        int[] route = new int[max + 1];
        for (final InstrumentsProperties.InstrumentConfig instrument : instruments.instruments()) {
            route[instrument.id()] = instrument.shard();
        }
        return route;
    }

    /// Session-facing matching transport. In `CHRONICLE` mode writes commands
    /// to `<chroniclePath>/commands/` and reads events from
    /// `<chroniclePath>/events/`; the matching JVM operates the inverse on
    /// the same files. Marked `@Primary` so unqualified injectors resolve
    /// uniquely if a second matching-transport bean is ever introduced.
    ///
    /// @param transport transport properties (queue capacity)
    /// @param codec     codec used in CHRONICLE mode
    /// @param aeron     the Aeron client, in AERON mode
    /// @param cluster   the connection to the matching cluster, in CLUSTER mode
    /// @return the session-facing matching transport
    @Bean
    @Primary
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(
            final TransportProperties transport, final Codec<MatchingCommand, MatchingEvent> codec,
            final ObjectProvider<MatchingChannelAeron> aeron, final ObjectProvider<MatchingChannelCluster> cluster) {
        if ("CLUSTER".equalsIgnoreCase(channelType)) {
            return cluster.getObject().transport();
        }
        if ("AERON".equalsIgnoreCase(channelType)) {
            MatchingChannelAeron client = aeron.getObject();
            MatchingChannelAeron.Settings settings = client.settings();
            return AeronTransport.sessionSide(client.aeron(), codec, settings.commands(), settings.events(),
                    settings.sendTimeoutMillis());
        }
        if ("CHRONICLE".equalsIgnoreCase(channelType)) {
            Path root = requireChroniclePath();
            LOG.info("Session matching transport: CHRONICLE rootDir={}", root);
            return new ChronicleQueueTransport<>(root, codec);
        }
        int capacity = transport.inboundQueueCapacity();
        LOG.info("Session matching transport: IN_PROCESS capacity={} (queues are JVM-local)",
            capacity);
        return new InProcessTransport<>(capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// `SessionTradingStateCache` fallback for `admin-active`-only JVMs where
    /// `SessionConfiguration` (the canonical producer in session-active) is
    /// not loaded. The `TradingScheduler` updates this cache as it fires
    /// per-instrument transitions; in an admin-only JVM the cache is local
    /// and unused (session-active maintains its own canonical cache
    /// via its own consumer of inbound state-change commands).
    ///
    /// @return the fallback session trading-state cache
    @Bean
    @ConditionalOnMissingBean(SessionTradingStateCache.class)
    public SessionTradingStateCache sessionTradingStateCache() {
        return new SessionTradingStateCache();
    }

    /// `OrderContextStore` fallback. `TradingScheduler` reserves this for a
    /// future GTD expiry scan / GTC re-validation path; in admin-only JVMs
    /// it's unused but the bean must exist to satisfy autowiring.
    ///
    /// @return the fallback order context store
    @Bean
    @ConditionalOnMissingBean(OrderContextStore.class)
    public OrderContextStore orderContextStore() {
        return new OrderContextStore();
    }

    /// `DailyVolumeStore` fallback. Same rationale as `OrderContextStore` —
    /// satisfies `TradingScheduler` autowiring in admin-only JVMs.
    ///
    /// @return the fallback daily-volume store
    @Bean
    @ConditionalOnMissingBean(DailyVolumeStore.class)
    public DailyVolumeStore dailyVolumeStore() {
        return new DailyVolumeStore();
    }

    private Path requireChroniclePath() {
        if (chroniclePath == null || chroniclePath.isBlank()) {
            throw new IllegalStateException(
                "market.transport.matching-channel.type=CHRONICLE requires "
                + "market.transport.matching-channel.chronicle-path to be set");
        }
        return Path.of(chroniclePath);
    }
}
