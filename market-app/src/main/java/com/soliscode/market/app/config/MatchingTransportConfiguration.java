/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.InMemoryLeaseManager;
import com.soliscode.market.matching.LeaseHolder;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.transport.aeron.AeronTransport;
import com.soliscode.market.transport.chronicle.ChronicleQueueTransport;
import com.soliscode.market.transport.chronicle.ChronicleQueueTransportMatchingSide;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.codec.text.TextCodec;
import com.soliscode.market.transport.inprocess.InProcessTransport;
import com.soliscode.market.transport.inprocess.InProcessTransportMatchingSide;

import io.aeron.driver.MediaDriver;

/// Role-gated source of the matching-engine transport beans for matching-only
/// JVMs (T-0091 Phase B-2 + B-3).
///
/// **Activation**: only when `market.topology=ROLE_DRIVEN` (orchestrator-driven
/// multi-process deploys) AND the role profile is active. Bean-definition
/// conflicts with `TopologyAConfiguration` / `TopologyBCConfiguration`
/// (`BeanDefinitionOverrideException` at registration time) prevented using
/// `@ConditionalOnMissingBean` alone — the topology-property guard ensures
/// mutual exclusion at definition registration, not just bean instantiation.
///
/// **Transport modes** (B-3, `market.transport.matching-channel.type`):
///
///   - `IN_PROCESS` (default): JCTools-backed queues. The matching JVM boots
///     but its transport queues are JVM-local; a separate session JVM cannot
///     reach this matching engine. Useful for boot-only smoke tests and the
///     `OrchestratorTopologyBMultiProcessIT` scaffolding before B-4 wires the
///     real inter-JVM transport.
///   - `CHRONICLE`: file-mediated IPC via [ChronicleQueueTransport] +
///     [ChronicleQueueTransportMatchingSide], rooted at
///     `market.transport.matching-channel.chronicle-path`. The session JVM's
///     [SessionTransportConfiguration] (B-3 follow-on) wires the matching-
///     facing side of the same queue pair. Both sides must point at the same
///     on-disk root.
///   - `AERON` (T-0092): over Aeron, across hosts (Topology C and D), with
///     [AeronTransport]; settings under `market.transport.matching-channel.aeron`
///     ([MatchingChannelAeron]). The session JVMs' [SessionTransportConfiguration]
///     opens the other side of the same channels.
@Configuration
@Profile({"matching-primary", "matching-standby"})
@ConditionalOnProperty(name = "market.topology", havingValue = "ROLE_DRIVEN")
public class MatchingTransportConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingTransportConfiguration.class);

    private final String channelType;
    private final String chroniclePath;
    private final String codecType;

    /// Creates the configuration, capturing the matching-channel transport
    /// and codec settings.
    ///
    /// @param channelTypeArg IN_PROCESS, CHRONICLE or AERON; default IN_PROCESS
    /// @param chroniclePathArg root dir for Chronicle Queue files in CHRONICLE mode
    /// @param codecTypeArg SBE or TEXT for the CHRONICLE codec; default SBE
    public MatchingTransportConfiguration(
            final @Value("${market.transport.matching-channel.type:IN_PROCESS}") String channelTypeArg,
            final @Value("${market.transport.matching-channel.chronicle-path:}") String chroniclePathArg,
            final @Value("${market.codec.type:SBE}") String codecTypeArg) {
        this.channelType = channelTypeArg;
        this.chroniclePath = chroniclePathArg;
        this.codecType = codecTypeArg;
    }

    /// Codec for `CHRONICLE` mode. Mirrors `TopologyBCConfiguration.codec`.
    /// Defined unconditionally so it's available whenever the role config
    /// activates; harmless in `IN_PROCESS` mode (the in-process transports
    /// don't encode).
    ///
    /// @return the matching command/event codec
    @Bean
    public Codec<MatchingCommand, MatchingEvent> codec() {
        if ("TEXT".equalsIgnoreCase(codecType)) {
            LOG.info("Matching transport codec: TEXT");
            return new TextCodec();
        }
        LOG.info("Matching transport codec: SBE");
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
                "matching-channel-matching");
    }

    /// Session-facing transport view. In `CHRONICLE` mode this writes to the
    /// `commands/` queue under `chroniclePath`; in `IN_PROCESS` mode the
    /// queues are JVM-local. Marked `@Primary` so unqualified injectors
    /// resolve uniquely (mirrors `TopologyA/BCConfiguration`'s pattern).
    ///
    /// In `AERON` mode there is no session-facing view in a matching JVM: the session JVMs open
    /// it. The bean is the matching side itself, so that the `matchingTransport` contract holds.
    ///
    /// @param transport transport properties (queue capacity)
    /// @param codec     codec used in CHRONICLE mode
    /// @param aeron     the Aeron client, in AERON mode
    /// @return the session-facing matching transport
    @Bean
    @Primary
    public Transport<MatchingCommand, MatchingEvent> matchingTransport(
            final TransportProperties transport, final Codec<MatchingCommand, MatchingEvent> codec,
            final ObjectProvider<MatchingChannelAeron> aeron) {
        if ("AERON".equalsIgnoreCase(channelType)) {
            return matchingSide(aeron.getObject(), codec);
        }
        if ("CHRONICLE".equalsIgnoreCase(channelType)) {
            Path root = requireChroniclePath();
            LOG.info("Matching transport: CHRONICLE rootDir={}", root);
            return new ChronicleQueueTransport<>(root, codec);
        }
        int capacity = transport.inboundQueueCapacity();
        LOG.info("Matching transport: IN_PROCESS capacity={}", capacity);
        return new InProcessTransport<>(capacity, InProcessTransport.QueueMode.MPSC);
    }

    /// Matching-engine view. In `CHRONICLE` mode this reads from the same
    /// `commands/` queue and writes to the `events/` queue — it does NOT wrap
    /// the session-facing transport bean above (the two are independent
    /// Chronicle Queue handles on the same on-disk paths). In `IN_PROCESS`
    /// mode it wraps the same `InProcessTransport` instance via
    /// [InProcessTransportMatchingSide].
    ///
    /// @param matchingTransport the session-facing transport (IN_PROCESS mode wraps it; in AERON
    ///        mode it is this view)
    /// @param codec             codec used in CHRONICLE mode
    /// @return the matching-engine transport view
    @Bean
    public Transport<MatchingCommand, MatchingEvent> matchingSideTransport(
            final Transport<MatchingCommand, MatchingEvent> matchingTransport,
            final Codec<MatchingCommand, MatchingEvent> codec) {
        if ("AERON".equalsIgnoreCase(channelType)) {
            return matchingTransport;
        }
        if ("CHRONICLE".equalsIgnoreCase(channelType)) {
            Path root = requireChroniclePath();
            return new ChronicleQueueTransportMatchingSide<>(root, codec);
        }
        InProcessTransport<MatchingCommand, MatchingEvent> ipt =
                (InProcessTransport<MatchingCommand, MatchingEvent>) matchingTransport;
        return new InProcessTransportMatchingSide<>(ipt);
    }

    /// Matching-side lease manager. With `market.lease.type=ETCD` (T-0092: a primary and a standby
    /// in separate processes, each receiving the commands) the lease is held in etcd, and only its
    /// holder emits events; otherwise in memory, held by this process alone.
    ///
    /// @param etcdLease the etcd lease, with `market.lease.type=ETCD`
    /// @return the matching lease manager
    @Bean
    public LeaseManager matchingLeaseManager(final ObjectProvider<EtcdMatchingLease> etcdLease) {
        EtcdMatchingLease lease = etcdLease.getIfAvailable();
        return lease != null ? lease.manager() : new InMemoryLeaseManager();
    }

    /// T-0092 — the matching lease in etcd, with `market.lease.type=ETCD`: key
    /// `market.lease.etcd.key` (default `/market/lease/matching/shard-0`).
    ///
    /// @param lease the lease settings
    /// @param environment the venue's configuration
    /// @return the etcd lease
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "market.lease.type", havingValue = "ETCD")
    public EtcdMatchingLease etcdMatchingLease(final LeaseProperties lease, final Environment environment) {
        List<String> endpoints = etcdEndpoints(lease);
        String key = environment.getProperty("market.lease.etcd.key", "/market/lease/matching/shard-0");
        String holder = environment.getProperty("spring.profiles.active", "matching") + "@"
                + ProcessHandle.current().pid();
        LOG.info("Matching lease: ETCD key={} ttlSeconds={} holder={}", key, lease.ttlSeconds(), holder);
        return new EtcdMatchingLease(endpoints, key, holder, Math.max(1, lease.ttlSeconds()));
    }

    /// The etcd endpoints of the matching lease.
    ///
    /// @param lease the lease settings
    /// @return `market.lease.etcd.endpoints`
    /// @throws IllegalStateException if there are none
    static List<String> etcdEndpoints(final LeaseProperties lease) {
        if (lease.etcd() == null || lease.etcd().endpoints() == null || lease.etcd().endpoints().isEmpty()) {
            throw new IllegalStateException("market.lease.type=ETCD requires market.lease.etcd.endpoints");
        }
        return lease.etcd().endpoints();
    }

    /// T-0092 — acquires and renews the etcd matching lease; when this process acquires it (a
    /// standby whose primary stopped or died), its instruments are promoted.
    ///
    /// @param leaseManager the matching lease manager
    /// @param lease the lease settings
    /// @param instruments this process's instruments
    /// @return the lease holder
    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(name = "market.lease.type", havingValue = "ETCD")
    public LeaseHolder matchingLeaseHolder(final LeaseManager leaseManager, final LeaseProperties lease,
            final MatchingInstruments instruments) {
        long heartbeatMillis = TimeUnit.SECONDS.toMillis(Math.max(1, lease.heartbeatIntervalSeconds()));
        return new LeaseHolder(leaseManager, heartbeatMillis, instruments::promoteAll);
    }

    private static Transport<MatchingCommand, MatchingEvent> matchingSide(final MatchingChannelAeron aeron,
            final Codec<MatchingCommand, MatchingEvent> codec) {
        MatchingChannelAeron.Settings settings = aeron.settings();
        return AeronTransport.matchingSide(aeron.aeron(), codec, settings.commands(), settings.events(),
                settings.sendTimeoutMillis());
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
