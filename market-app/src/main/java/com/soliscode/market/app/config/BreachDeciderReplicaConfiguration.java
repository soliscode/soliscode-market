/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.ReplicaSettings;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;
import com.soliscode.market.session.BreachDecider;
import com.soliscode.market.session.BreachLevelLists;
import com.soliscode.market.session.LimitResolver;
import com.soliscode.market.session.LimitType;
import com.soliscode.market.session.RiskKeysRegistrar;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;

/// T-0588 (ADR 060) — an aggregation replica's part in deciding the venue's breach levels
/// (profile `aggregation-replica`): the lease, the decider's thread ([DeciderWorker]) and its step
/// on the replica's applying thread ([ReplicaDecider]).
///
/// Settings, under `market.aggregation.decider`:
///
/// | Key | |
/// |---|---|
/// | `mode` | `off` (default: never decides), `lease` (campaigns for the etcd lease) or `always` (no lease) |
/// | `etcd-endpoints` | The orchestrator's etcd, separated by commas; required with `lease` |
/// | `key-prefix` | The lease key's prefix; default `/market/orchestrator/` |
/// | `region` | The venue's region; required with `lease` |
/// | `holder-id` | This replica's name in the lease's value; default the host's name |
/// | `lease-ttl` | The etcd lease's time to live; default `5s` |
///
/// `always` is for a cluster without etcd, on one replica only.
///
/// The decider also reads the venue's firms (`market.firms[]`), their limits (`market.risk.*`,
/// `market.pre-trade.max-firm-resting-orders`) and the levels' lists (`market.risk.breach-levels.*`),
/// at the start only.
@Configuration
@Profile("aggregation-replica")
public class BreachDeciderReplicaConfiguration {

    static final String PREFIX = "market.aggregation.decider.";
    /// The first answer stream of the decider's shard clients (shard `n`: this plus `n`), apart from
    /// the leader watch's (4240) and a gateway's (4260).
    static final int ANSWER_STREAM_BASE = 4280;

    private static final Logger LOG = LoggerFactory.getLogger(BreachDeciderReplicaConfiguration.class);
    private static final String DECIDED = "The breach levels the deciding replica set and released, by the "
            + "level's action (ADR 059, ADR 060)";

    /// The mode of a replica.
    enum Mode {
        /// Never decides.
        OFF,
        /// Campaigns for the etcd lease.
        LEASE,
        /// Decides with no lease (a cluster without etcd).
        ALWAYS
    }

    /// Creates the configuration.
    public BreachDeciderReplicaConfiguration() {
    }

    /// The replica's decider, or none ([ReplicaDeciding#none]) in mode `off`.
    ///
    /// @param environment the venue's configuration
    /// @param risk the firms' limits
    /// @param preTrade the firm resting-order limit
    /// @param membership the firms
    /// @return the decider's parts
    @Bean(destroyMethod = "close")
    ReplicaDeciding replicaDeciding(final Environment environment, final RiskProperties risk,
            final PreTradeProperties preTrade, final MembershipService membership) {
        Mode mode = mode(environment);
        BreachLevelLists lists = BreachLevelSettings.resolve(environment);
        if (mode == Mode.OFF) {
            if (!lists.isOff()) {
                LOG.warn("Breach levels are set ({}) and this replica does not decide them ({}mode=off): unless "
                        + "another replica decides, no level is set or released on this cluster",
                        BreachLevelSettings.PREFIX, PREFIX);
            }
            return ReplicaDeciding.none();
        }
        ReplicaSettings settings = AggregationReplicaConfiguration.settings(environment);
        List<String> ingress = new ArrayList<>();
        for (final ShardSource shard : settings.shards()) {
            ingress.add(shard.ingressEndpoints());
        }
        String egress = ReplicaSettings.hostOf(settings.replayEndpoint()) + ":0";
        DeciderWorker worker = new DeciderWorker(lease(environment, mode),
                DeciderWorker.cluster(settings.aeronDirectory(), ingress, egress, ANSWER_STREAM_BASE),
                settings.shards().size());
        ReplicaDecider step = new ReplicaDecider(worker, lists, limits(risk, preTrade, membership),
                settings.shards().size(), BreachDecider.DEFAULT_RESEND_NANOS);
        LOG.info("Breach levels: this replica may decide them ({}mode={}); lists: {}", PREFIX,
                mode.name().toLowerCase(Locale.ROOT), lists.isOff() ? "none" : lists);
        return new ReplicaDeciding(worker, step);
    }

    /// The decider's gauges and counters (`observability.md`): `aggregation.decider.holder`,
    /// `.fenced`, `.take-ups`, `.wrong-version` and `.decided{action,change}`.
    ///
    /// @param deciding the decider's parts
    /// @return the binder
    @Bean
    MeterBinder replicaDeciderMeters(final ReplicaDeciding deciding) {
        return registry -> {
            DeciderWorker worker = deciding.worker();
            ReplicaDecider step = deciding.step();
            if (worker == null || step == null) {
                return;
            }
            Gauge.builder("aggregation.decider.holder", step, s -> s.decider() == null ? 0 : 1)
                    .description("1 while this replica holds the deciding lease and decides (ADR 060)")
                    .register(registry);
            FunctionCounter.builder("aggregation.decider.fenced", worker, DeciderWorker::fencedCount)
                    .description("Holdings this replica ended: fenced, the lease lost, or a fault (ADR 060)")
                    .register(registry);
            FunctionCounter.builder("aggregation.decider.take-ups", step, ReplicaDecider::takeUps)
                    .description("Times this replica took up the shards' states as the decider (ADR 060)")
                    .register(registry);
            Gauge.builder("aggregation.decider.wrong-version", worker, w -> w.wrongVersion() ? 1 : 0)
                    .description("1 once a shard answered WRONG_VERSION: this replica decides no more until "
                            + "restarted (ADR 060)")
                    .register(registry);
            for (final BreachAction action : BreachAction.values()) {
                if (action == BreachAction.NONE) {
                    continue;
                }
                String tag = action.name().toLowerCase(Locale.ROOT).replace('_', '-');
                FunctionCounter.builder("aggregation.decider.decided", step, s -> s.setCount(action))
                        .description(DECIDED).tag("action", tag).tag("change", "set").register(registry);
                FunctionCounter.builder("aggregation.decider.decided", step, s -> s.releasedCount(action))
                        .description(DECIDED).tag("action", tag).tag("change", "released").register(registry);
            }
        };
    }

    /// Reads the mode.
    ///
    /// @param environment the venue's configuration
    /// @return the mode
    /// @throws IllegalStateException for an unknown mode
    static Mode mode(final Environment environment) {
        String value = environment.getProperty(PREFIX + "mode", "off").trim();
        try {
            return Mode.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(PREFIX + "mode is off, lease or always, not " + value, e);
        }
    }

    private static DeciderLease lease(final Environment environment, final Mode mode) {
        if (mode == Mode.ALWAYS) {
            return DeciderLease.always();
        }
        String endpoints = environment.getProperty(PREFIX + "etcd-endpoints", "");
        String region = environment.getProperty(PREFIX + "region", "");
        if (endpoints.isBlank() || region.isBlank()) {
            throw new IllegalStateException(PREFIX + "mode=lease requires " + PREFIX + "etcd-endpoints and "
                    + PREFIX + "region");
        }
        Duration ttl = environment.getProperty(PREFIX + "lease-ttl", Duration.class, Duration.ofSeconds(5));
        if (ttl.toSeconds() < 2) {
            throw new IllegalStateException(PREFIX + "lease-ttl is at least 2s, not " + ttl);
        }
        return new EtcdDeciderLease(endpoints, environment.getProperty(PREFIX + "key-prefix", "/market/orchestrator/"),
                region, environment.getProperty(PREFIX + "holder-id", hostName()), ttl);
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (final UnknownHostException e) {
            return "aggregation-replica";
        }
    }

    /// The firms' limits as a gateway resolves them at its start (Rule CFG-2): the firm open exposure
    /// through the limits' resolver over `market.risk.*` and the firms' own limits, and the one firm
    /// resting-order limit. A runtime change (Rule CFG-3) does not reach a replica (ADR 060, section 3).
    static ReplicaDecider.Limits limits(final RiskProperties risk, final PreTradeProperties preTrade,
            final MembershipService membership) {
        LimitResolver resolver = new LimitResolver(new InMemorySystemConfigService(
                new RiskBeansConfiguration().configProvider(risk),
                new ConfigKeyCatalogImpl(List.of(new RiskKeysRegistrar()))), membership);
        long resting = preTrade.maxFirmRestingOrders() == null ? 0L : preTrade.maxFirmRestingOrders();
        return new ReplicaDecider.Limits() {
            @Override
            public long limit(final int firm, final BreachLimit limit) {
                return limit == BreachLimit.FIRM_OPEN_EXPOSURE
                        ? resolver.resolve(LimitType.MAX_FIRM_OPEN_EXPOSURE, 0, 0, firm, 0) : resting;
            }

            @Override
            public int[] firms() {
                return membership.allFirms().stream().mapToInt(Firm::id).toArray();
            }
        };
    }

    /// The decider's parts in a replica, or none.
    ///
    /// @param worker the decider's thread, or `null` in mode `off`
    /// @param step the step on the applying thread, or `null` in mode `off`
    record ReplicaDeciding(@Nullable DeciderWorker worker, @Nullable ReplicaDecider step)
            implements AutoCloseable {

        static ReplicaDeciding none() {
            return new ReplicaDeciding(null, null);
        }

        /// Starts the decider's thread, if any.
        void start() {
            DeciderWorker w = worker;
            if (w != null) {
                w.start();
            }
        }

        @Override
        public void close() {
            DeciderWorker w = worker;
            if (w != null) {
                w.close();
            }
        }
    }
}
