/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.api.ConfigProvider;
import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.MarketDataOutput;
import com.soliscode.market.cluster.MatchingClusterMember;
import com.soliscode.market.cluster.MatchingClusteredService;
import com.soliscode.market.cluster.MatchingVenue;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.FillEntryPool;
import com.soliscode.market.matching.InstrumentRouter;
import com.soliscode.market.matching.MatchingInstruments;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

/// ADR 041 (T-0092) — a member of a shard's matching cluster (profile `matching-member`): the
/// venue's matching engine, built by [MatchingConfiguration] as for any matching role, run as the
/// cluster's service ([MatchingClusteredService]) by a [MatchingClusterMember].
///
/// What the cluster replaces is not wired here: no matching thread pool (the service thread
/// dispatches), no command log, recovery or venue snapshotter (the cluster log and its snapshots),
/// no lease (the cluster elects its leader), and no config-thread collar reloader (a collar change
/// is a command in the log). The processors send their events to the member's output stream, which
/// only the leader publishes; every member computes every event, so the processors' lease is
/// always held.
///
/// Settings, under `market.cluster`:
///
/// | Key | Default | |
/// |-----|---------|---|
/// | `member-id` | (required) | this member's id, 0..n-1 |
/// | `hosts` | (required) | each member's host address, by id, comma-separated |
/// | `base-port` | (required) | the cluster's first port: member `i` uses `base-port + 10 i + 1..5` |
/// | `dir` | (required) | this member's directory: driver, archive, log and snapshots |
/// | `output-channel` | `aeron:udp?control-mode=manual` | the output stream's channel |
/// | `output-destinations` | none | each consumer's endpoint (session, admin, market data) |
/// | `output-stream-id` | 4100 | the output stream's id |
/// | `output-ring` | 32768 | records each member keeps to serve replays; a power of two |
/// | `idle` | `backoff` | the members' idle strategy: `busy`, `yield` or `backoff` |
/// | `leader-heartbeat-timeout-ms` | 10000 | how long followers wait for the leader before electing another |
/// | `shards` | 1 | how many shards this process is a member of (one member of each) |
/// | `shard-<n>.base-port`, `shard-<n>.dir`, `shard-<n>.output-destinations` | (n ≥ 1) | shard `n`'s |
///
/// With more than one shard (ADR 041, "Migration"), shard 0 is the venue's matching beans and the
/// others are built from the [MatchingInstrumentsRecipe], each with its own pools, admin processor
/// and service thread; each shard creates its configured instruments (their `shard` setting) at
/// start, and an instrument that moves to it on arrival. Fills carry the shard id.
///
/// With `market.readiness-file` set (by the orchestrator), the member creates that file once it
/// has joined the cluster and caught up.
///
/// T-0266: each shard's processors write their market data (books, deltas, trades, trading states)
/// to the shard's output stream ([ClusterMarketData]), for the market-data processes.
@Configuration
@Profile("matching-member")
public class ClusterMemberConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ClusterMemberConfiguration.class);
    private static final String PREFIX = "market.cluster.";

    /// Creates the configuration.
    public ClusterMemberConfiguration() {
    }

    /// The processors' session transport: forwards their events to the output stream once the
    /// service has started. Named as the matching roles' transport is, so [MatchingConfiguration]
    /// builds the processors the same way.
    ///
    /// @return the forwarder
    @Bean
    public OutputForwarder<MatchingCommand, MatchingEvent> matchingSideTransport() {
        return new OutputForwarder<>();
    }

    /// T-0266: shard 0's market data, written to its output stream.
    ///
    /// @param recipe builds the shard's market data
    /// @param bookChangedPool shard 0's BookChanged buffer pool
    /// @return the market data
    @Bean
    public ClusterMarketData clusterMarketData(final MatchingInstrumentsRecipe recipe,
            final BookChangedBufferPool bookChangedPool) {
        return recipe.clusterMarketData(bookChangedPool, recipe.newBookDeltaPool());
    }

    /// Always held: every member's processors emit every event (numbered alike on every member);
    /// only the leader's output stream publishes them.
    ///
    /// @return the lease
    @Bean
    public LeaseManager matchingLeaseManager() {
        return new AlwaysHeld();
    }

    /// T-0511: each member's gauges, tagged with its shard:
    ///
    /// - `matching.cluster.command-range.used`: the share, 0 to 1, of the command numbers a fill id
    ///   holds that the shard has used. At 1 it takes no more orders.
    /// - `matching.cluster.log.incarnations`: how many incarnations the shard's log has had: 1, and
    ///   one more for each fork of a restored log.
    /// - `matching.cluster.requests.other-version`: requests refused as of another release's format.
    ///
    /// @param members the running members
    /// @return the binder
    @Bean
    public MeterBinder matchingClusterMeters(final Members members) {
        return registry -> {
            for (int shard = 0; shard < members.all().size(); shard++) {
                MatchingClusteredService service = members.all().get(shard).service();
                String tag = Integer.toString(shard);
                Gauge.builder("matching.cluster.command-range.used", service,
                        MatchingClusteredService::commandRangeUsed).tag("shard", tag).register(registry);
                Gauge.builder("matching.cluster.log.incarnations", service,
                        MatchingClusteredService::incarnationCount).tag("shard", tag).register(registry);
                Gauge.builder("matching.cluster.requests.other-version", service,
                        MatchingClusteredService::otherVersionRequests).tag("shard", tag).register(registry);
            }
        };
    }

    /// The members of this process: one of each shard's cluster, each with its clustered media
    /// driver, archive, consensus module and matching service.
    ///
    /// @param environment the venue's configuration
    /// @param instruments shard 0's instruments
    /// @param admin shard 0's admin command processor (the bustable-fill index)
    /// @param router wires shard 0's processors (admin processor, listeners) before its service starts
    /// @param output shard 0's event forwarder
    /// @param recipe builds the other shards' instruments
    /// @param matching matching properties (the fill index's size)
    /// @param configProvider the config provider of the other shards' admin processors
    /// @param marketData shard 0's market data (T-0266)
    /// @return the running members
    @Bean(destroyMethod = "close")
    public Members matchingClusterMembers(final Environment environment,
            final MatchingInstruments instruments, final AdminCommandProcessor admin, final InstrumentRouter router,
            final @Qualifier("matchingSideTransport") OutputForwarder<MatchingCommand, MatchingEvent> output,
            final MatchingInstrumentsRecipe recipe, final MatchingProperties matching,
            final ConfigProvider configProvider, final ClusterMarketData marketData) {
        int shards = environment.getProperty(PREFIX + "shards", Integer.class, 1);
        List<MatchingClusterMember> members = new ArrayList<>();
        // T-0266: the processors' trades and trading states go to the output stream too (the router
        // wired the admin processor only: a member has no MD event channel).
        instruments.setInitializer(processor -> {
            processor.setAdminCommandProcessor(admin);
            processor.setMatchingEventListener(marketData.producer());
        });
        members.add(launch(environment, 0, factory(output, marketData, instruments, admin),
                "shard 0, the instrument router's"));
        for (int shard = 1; shard < shards; shard++) {
            OutputForwarder<MatchingCommand, MatchingEvent> shardOutput = new OutputForwarder<>();
            int createdShard = shard;
            BookChangedBufferPool bookPool = recipe.newBookChangedPool();
            ClusterMarketData shardMarketData = recipe.clusterMarketData(bookPool, recipe.newBookDeltaPool());
            MatchingInstruments shardInstruments = recipe.build(shardOutput, configured -> configured == createdShard,
                    bookPool, shardMarketData);
            int fillIndexSize = matching.orderStatePoolSize();
            AdminCommandProcessor shardAdmin = new AdminCommandProcessor(shardInstruments,
                    new FillEntryPool(fillIndexSize), fillIndexSize, configProvider);
            shardInstruments.setInitializer(processor -> {
                processor.setAdminCommandProcessor(shardAdmin);
                processor.setMatchingEventListener(shardMarketData.producer());
            });
            shardInstruments.fillIdShard(shard);
            members.add(launch(environment, shard, factory(shardOutput, shardMarketData, shardInstruments, shardAdmin),
                    "shard " + shard));
        }
        Members running = new Members(List.copyOf(members));
        String readiness = environment.getProperty("market.readiness-file", "");
        if (!readiness.isBlank()) {
            announceReadiness(running, Path.of(readiness));
        }
        return running;
    }

    private static MatchingVenue.Factory factory(final OutputForwarder<MatchingCommand, MatchingEvent> output,
            final ClusterMarketData marketData, final MatchingInstruments instruments,
            final AdminCommandProcessor admin) {
        return new MatchingVenue.Factory() {
            @Override
            public MatchingVenue create(final Transport<Object, Object> transport) {
                output.target(transport);
                return new MatchingVenue(instruments, admin);
            }

            @Override
            public MatchingVenue create(final Transport<Object, Object> transport,
                    final MarketDataOutput marketDataOut) {
                marketData.output(marketDataOut);
                return create(transport);
            }
        };
    }

    /// Launches this process's member of one shard: shard 0's settings are the plain keys, shard
    /// `n`'s are under `shard-<n>.`.
    private static MatchingClusterMember launch(final Environment environment, final int shard,
            final MatchingVenue.Factory factory, final String wiring) {
        String shardPrefix = shard == 0 ? "" : "shard-" + shard + ".";
        int memberId = Integer.parseInt(required(environment, "member-id"));
        List<String> hosts = List.of(required(environment, "hosts").split(","));
        MatchingClusterMember.Spec spec = new MatchingClusterMember.Spec(memberId, hosts,
                Integer.parseInt(required(environment, shardPrefix + "base-port")),
                new File(required(environment, shardPrefix + "dir")), false,
                environment.getProperty(PREFIX + "idle", "backoff"),
                environment.getProperty(PREFIX + "leader-heartbeat-timeout-ms", Long.class, 10_000L));
        MatchingClusteredService service = new MatchingClusteredService(factory,
                environment.getProperty(PREFIX + "output-channel", "aeron:udp?control-mode=manual"),
                List.of(environment.getProperty(PREFIX + shardPrefix + "output-destinations", String[].class,
                        new String[0])),
                environment.getProperty(PREFIX + "output-stream-id", Integer.class, ClusterProtocol.OUTPUT_STREAM_ID),
                // T-0266: half T-0092's 65536, as each record slot doubled (market data's books).
                environment.getProperty(PREFIX + "output-ring", Integer.class, 1 << 15));
        // T-0511: the shard is part of each output record's identity.
        service.shard(shard);
        LOG.info("Matching cluster member {} of shard {}, of {} (base port {}, dir {}); {}", memberId, shard, hosts,
                spec.basePort(), spec.baseDir(), wiring);
        return MatchingClusterMember.launch(spec, service);
    }

    /// T-0092: creates the orchestrator's readiness file once every member has joined its cluster
    /// and caught up, so that a rolling deploy restarts the next host's members only then.
    private static void announceReadiness(final Members members, final Path file) {
        Thread thread = new Thread(() -> announceWhenJoined(members, file), "cluster-member-readiness");
        thread.setDaemon(true);
        thread.start();
    }

    private static void announceWhenJoined(final Members members, final Path file) {
        if (!awaitJoined(() -> members.all().stream().allMatch(MatchingClusterMember::isJoined))) {
            return;
        }
        MatchingClusterMember member = members.all().get(0);
        writeReadiness(file, member.spec().memberId(), member.service().role().name());
    }

    /// Waits, checking every 50 ms, until every member has joined.
    ///
    /// @param joined whether every member has joined
    /// @return `true` once they have, `false` if the thread is interrupted first
    static boolean awaitJoined(final BooleanSupplier joined) {
        while (!joined.getAsBoolean()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            if (Thread.currentThread().isInterrupted()) {
                return false;
            }
        }
        return true;
    }

    /// Writes the readiness file, holding the first member's cluster role; a failure is logged.
    ///
    /// @param file the readiness file
    /// @param memberId the first member's id
    /// @param role the first member's cluster role
    static void writeReadiness(final Path file, final int memberId, final String role) {
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(file, role);
            LOG.info("Matching cluster member {} joined the cluster ({}); readiness in {}",
                    memberId, role, file);
        } catch (final IOException e) {
            LOG.warn("Matching cluster member: could not write the readiness file {}: {}", file, e.toString());
        }
    }

    /// This process's members, one of each shard, by shard id.
    ///
    /// @param all the members
    public record Members(List<MatchingClusterMember> all) implements AutoCloseable {

        /// Stops every member.
        @Override
        public void close() {
            for (final MatchingClusterMember member : all) {
                member.close();
            }
        }
    }

    private static String required(final Environment environment, final String key) {
        String value = environment.getProperty(PREFIX + key, "");
        if (value.isBlank()) {
            throw new IllegalStateException("profile matching-member requires " + PREFIX + key);
        }
        return value;
    }

    /// Forwards the processors' events to the member's output stream, set when the service starts.
    /// Generic, as the matching side's transports are, so that the events the processors send
    /// through `Transport<MatchingCommand, MatchingEvent>` pass without a cast.
    ///
    /// @param <C> the command type, as the processors see it
    /// @param <E> the event type
    public static final class OutputForwarder<C, E> implements Transport<C, E> {
        private volatile @Nullable Transport<Object, Object> target;

        /// Creates a forwarder with no target yet: events sent before the service starts are dropped.
        public OutputForwarder() {
        }

        void target(final Transport<Object, Object> targetArg) {
            this.target = targetArg;
        }

        @Override
        public boolean send(final C message) {
            Transport<Object, Object> out = target;
            return out == null || out.send(message);
        }

        @Override
        public @Nullable E poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<E> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
            // The output stream belongs to the service.
        }
    }

    /// A lease that every member holds.
    private static final class AlwaysHeld implements LeaseManager {
        @Override
        public long tryAcquire() {
            return 1L;
        }

        @Override
        public void heartbeat(final long fencingToken) {
            // Nothing to renew.
        }

        @Override
        public void release(final long fencingToken) {
            // Nothing to release.
        }

        @Override
        public boolean isHeld() {
            return true;
        }

        @Override
        public long currentFencingToken() {
            return 1L;
        }
    }
}
