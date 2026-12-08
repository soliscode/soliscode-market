/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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
import com.soliscode.market.cluster.OutputRecorder;
import com.soliscode.market.cluster.ShardMember;
import com.soliscode.market.matching.AdminCommandProcessor;
import com.soliscode.market.matching.BookChangedBufferPool;
import com.soliscode.market.matching.FillEntryPool;
import com.soliscode.market.matching.InstrumentRouter;
import com.soliscode.market.matching.MatchingInstruments;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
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
/// | `log-prune-interval` | never | T-0533: how often a member prunes its log (see below) |
/// | `output-retention` | for ever | T-0524: how long a member keeps its output recording (see below) |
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
///
/// T-0533 (ADR 041, "The output on disk"): each member records its shard's output in its own
/// archive, under `dir`, beside the log. A gap in the recording is filled by a second venue of the
/// shard, built from the same recipe ([#replicaFactory]) for as long as the fill lasts: a member's
/// heap must hold two venues. A member whose recording is refused is closed; the process goes on
/// with its other shards' members, and reports it (`matching.cluster.output.recording.state`).
/// `log-prune-interval` is a duration (`1h`); a prune never removes log that the newest snapshot
/// taken before the recording's last record needs. Once a member has pruned, a member with an
/// empty directory cannot catch up from the log alone (`RELEASES.md`).
///
/// T-0524 (ADR 063, section 5): `output-retention` is a duration (`7d`). Once a minute, a member removes from the
/// front of its output recording each whole segment file last written longer ago, never the one being written;
/// its log can then be pruned up to the entry of the recording's new first record. A consumer further behind
/// stops with an error, and must be cleared (`settings.md`).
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
    /// - `matching.cluster.requests.malformed`: requests not read because their length is not one
    ///   their kind can have (T-0520).
    /// - `matching.cluster.replays.refused`: replay requests that this member refused as the leader,
    ///   because its ring no longer held their first record (T-0543).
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
                Gauge.builder("matching.cluster.requests.malformed", service,
                        MatchingClusteredService::malformedRequests).tag("shard", tag).register(registry);
                Gauge.builder("matching.cluster.replays.refused", service,
                        MatchingClusteredService::replayRefusals).tag("shard", tag).register(registry);
                recordingMeters(registry, members.all().get(shard).recorder(), tag);
            }
        };
    }

    /// T-0533: the gauges of a member's output recording, tagged with its shard:
    ///
    /// - `matching.cluster.output.recording.state`: 0 the service writes it, 1 a gap is being filled
    ///   (or the member has just started), 2 a fill or an extension failed and is tried again,
    ///   3 refused (the member is stopped).
    /// - `matching.cluster.output.recording.checked`: 1 once the recording's last record has been
    ///   compared with this log's, 0 before.
    /// - `matching.cluster.output.recording.lag-bytes`: the publication's position less the position
    ///   that the archive has written.
    /// - `matching.cluster.output.recording.behind`: records that the service has made and the
    ///   recording lacks.
    /// - `matching.cluster.output.recording.fills`: gaps filled since start.
    /// - `matching.cluster.output.recording.unfilled-seconds`: how long the current gap has lasted.
    /// - `matching.cluster.log.kept-before-snapshot-bytes`: the log kept before the newest snapshot.
    /// - `matching.cluster.log.name-failures` (T-0539): how often naming the log's recording in the
    ///   archive failed; a reader on another host passes the member by until it is named.
    private static void recordingMeters(final MeterRegistry registry, final OutputRecorder recorder,
            final String shard) {
        Gauge.builder("matching.cluster.output.recording.state", recorder, OutputRecorder::state)
                .tag("shard", shard).register(registry);
        Gauge.builder("matching.cluster.output.recording.checked", recorder, r -> r.checked() ? 1 : 0)
                .tag("shard", shard).register(registry);
        Gauge.builder("matching.cluster.output.recording.lag-bytes", recorder, OutputRecorder::lagBytes)
                .tag("shard", shard).register(registry);
        Gauge.builder("matching.cluster.output.recording.behind", recorder, OutputRecorder::behind)
                .tag("shard", shard).register(registry);
        Gauge.builder("matching.cluster.output.recording.fills", recorder, OutputRecorder::fills)
                .tag("shard", shard).register(registry);
        Gauge.builder("matching.cluster.output.recording.unfilled-seconds", recorder,
                OutputRecorder::unfilledSeconds).tag("shard", shard).register(registry);
        Gauge.builder("matching.cluster.log.kept-before-snapshot-bytes", recorder,
                OutputRecorder::keptBeforeSnapshotBytes).tag("shard", shard).register(registry);
        Gauge.builder("matching.cluster.log.name-failures", recorder, OutputRecorder::logNameFailures)
                .tag("shard", shard).register(registry);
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
                replicaFactory(recipe, matching, configProvider, 0, shards), "shard 0, the instrument router's"));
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
                    replicaFactory(recipe, matching, configProvider, shard, shards), "shard " + shard));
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

    /// T-0533: builds the second venue of a shard, which fills a gap in the member's output
    /// recording: as the shard's own venue is built, from the same recipe, with pools, an admin
    /// processor, a forwarder and market data of its own. It shares nothing with the venue that
    /// trades, and its processors have no meters.
    ///
    /// @param recipe the venue's recipe
    /// @param matching matching properties (the fill index's size)
    /// @param configProvider the config provider of the admin processor
    /// @param shard the shard
    /// @param shards how many shards the process is a member of
    /// @return the factory; `null` if the recipe's processors write to a log or a journal that a
    ///         second venue would write to as well (a gap is then not filled, and the recorder says so)
    static MatchingVenue.@Nullable Factory replicaFactory(final MatchingInstrumentsRecipe recipe,
            final MatchingProperties matching, final ConfigProvider configProvider, final int shard,
            final int shards) {
        MatchingInstrumentsRecipe replica = recipe.replica();
        if (replica == null) {
            LOG.warn("Shard {}: the matching processors write to an event log or journal, so no second venue can "
                    + "be built: a gap in the member's output recording will not be filled", shard);
            return null;
        }
        return new MatchingVenue.Factory() {
            @Override
            public MatchingVenue create(final Transport<Object, Object> transport) {
                throw new IllegalStateException("a member's second venue is built with its market data");
            }

            @Override
            public MatchingVenue create(final Transport<Object, Object> transport,
                    final MarketDataOutput marketDataOut) {
                OutputForwarder<MatchingCommand, MatchingEvent> output = new OutputForwarder<>();
                output.target(transport);
                BookChangedBufferPool bookPool = replica.newBookChangedPool();
                ClusterMarketData marketData = replica.clusterMarketData(bookPool, replica.newBookDeltaPool());
                marketData.output(marketDataOut);
                // As MatchingConfiguration creates shard 0's instruments, and this class the others'.
                MatchingInstruments instruments = replica.build(output,
                        configured -> shards == 1 || configured == shard, bookPool, marketData);
                int fillIndexSize = matching.orderStatePoolSize();
                AdminCommandProcessor admin = new AdminCommandProcessor(instruments,
                        new FillEntryPool(fillIndexSize), fillIndexSize, configProvider);
                instruments.setInitializer(processor -> {
                    processor.setAdminCommandProcessor(admin);
                    processor.setMatchingEventListener(marketData.producer());
                });
                instruments.fillIdShard(shard);
                return new MatchingVenue(instruments, admin);
            }
        };
    }

    /// Launches this process's member of one shard: shard 0's settings are the plain keys, shard
    /// `n`'s are under `shard-<n>.`.
    private static MatchingClusterMember launch(final Environment environment, final int shard,
            final MatchingVenue.Factory factory, final MatchingVenue.@Nullable Factory replica,
            final String wiring) {
        String shardPrefix = shard == 0 ? "" : "shard-" + shard + ".";
        int memberId = Integer.parseInt(required(environment, "member-id"));
        List<String> hosts = List.of(required(environment, "hosts").split(","));
        ShardMember.Spec spec = new ShardMember.Spec(memberId, hosts,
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
        Duration prune = environment.getProperty(PREFIX + "log-prune-interval", Duration.class, Duration.ZERO);
        Duration retention = environment.getProperty(PREFIX + "output-retention", Duration.class, Duration.ZERO);
        return MatchingClusterMember.launch(spec, service,
                MatchingClusterMember.Recording.of(replica, prune.toNanos(), retention.toNanos()));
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
