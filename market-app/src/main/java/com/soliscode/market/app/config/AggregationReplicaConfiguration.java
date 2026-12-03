/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.Replica;
import com.soliscode.market.aggregation.ReplicaSettings;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.cluster.OutputRecordingScan;

import io.aeron.CommonContext;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

/// T-0539 (ADR 054, ADR 055) — an aggregation replica, in a process of its own
/// (`market.topology=ROLE_DRIVEN`, profile `aggregation-replica`). It reads every matching shard's
/// output and log recordings from a follower of the shard, keeps each client order's record, and
/// writes checkpoints, which are a store. It sends nothing to a shard.
///
/// Settings, under `market.aggregation`:
///
/// | Key | |
/// |---|---|
/// | `dir` | The replica's directory: its checkpoints. Required. |
/// | `hosts` | The host of each cluster member, by member id, as `market.cluster.hosts`. Required. |
/// | `shards` | How many shards it reads. Default 1. |
/// | `[shard-<n>.]base-port` | Each shard's cluster base port, as `market.cluster.[shard-<n>.]base-port`. Required. |
/// | `replay-endpoint` | Where the members' archives send replays: this host and a port. Required. |
/// | `checkpoint-interval` | How often a checkpoint is written. Default `1m`. |
/// | `log-read-interval` | The least time between two reads of a shard's log. Default `20ms`. |
/// | `checkpoint-history` | How long one checkpoint an hour is kept. Default `24h`. |
/// | `aeron-dir` | The replica's media driver. Default: Aeron's default directory. |
/// | `archive-response-endpoint` | Where the archives answer. Default: the replay endpoint's host, any port. |
/// | `egress-endpoint` | Where the clusters answer. Default: the replay endpoint's host, any port. |
/// | `checkpoint-endpoint` | Where this replica answers a peer's request for a checkpoint. Unset: it answers none. |
/// | `peers` | The other replicas' checkpoint endpoints, separated by commas. |
///
/// `market.readiness-file` is written while the replica is ready, and removed while it waits or
/// after it has stopped reading.
@Configuration
@Profile("aggregation-replica")
public class AggregationReplicaConfiguration {

    private static final String PREFIX = "market.aggregation.";

    /// Creates the configuration.
    public AggregationReplicaConfiguration() {
    }

    /// The replica, started. A newest checkpoint that is refused fails the start of the process.
    ///
    /// @param environment the venue's configuration
    /// @return the running replica
    @Bean(destroyMethod = "close")
    public Replica aggregationReplica(final Environment environment) {
        Replica replica = new Replica(settings(environment));
        replica.start();
        return replica;
    }

    /// Reads the replica's settings.
    ///
    /// @param environment the venue's configuration
    /// @return the settings
    /// @throws IllegalStateException if a required setting is missing
    static ReplicaSettings settings(final Environment environment) {
        List<String> hosts = list(required(environment, "hosts"));
        int shards = environment.getProperty(PREFIX + "shards", Integer.class, 1);
        List<ShardSource> sources = new ArrayList<>();
        for (int shard = 0; shard < shards; shard++) {
            String key = (shard == 0 ? "" : "shard-" + shard + ".") + "base-port";
            sources.add(new ShardSource(hosts, Integer.parseInt(required(environment, key))));
        }
        String replay = required(environment, "replay-endpoint");
        String anyPort = host(replay) + ":0";
        String checkpoint = environment.getProperty(PREFIX + "checkpoint-endpoint", "");
        String readiness = environment.getProperty("market.readiness-file", "");
        return new ReplicaSettings(Path.of(required(environment, "dir")), sources,
                environment.getProperty(PREFIX + "checkpoint-interval", Duration.class, Duration.ofMinutes(1)),
                environment.getProperty(PREFIX + "log-read-interval", Duration.class, Duration.ofMillis(20)),
                environment.getProperty(PREFIX + "checkpoint-history", Duration.class, Duration.ofHours(24)),
                environment.getProperty(PREFIX + "aeron-dir", CommonContext.getAeronDirectoryName()),
                replay, environment.getProperty(PREFIX + "archive-response-endpoint", anyPort),
                environment.getProperty(PREFIX + "egress-endpoint", anyPort),
                checkpoint.isBlank() ? null : checkpoint, list(environment.getProperty(PREFIX + "peers", "")),
                readiness.isBlank() ? null : Path.of(readiness));
    }

    /// The replica's gauges (`observability.md`, "Aggregation Replica"). For the replica:
    /// `aggregation.replica.ready`, `.stopped`, `.waiting`, `.incomplete`, `.records`,
    /// `.moved-instruments`, `.checkpoints`, `.checkpoint.bytes`, `.checkpoint.write-millis`. For
    /// each shard, tagged `shard`: `aggregation.replica.shard.member`, `.record`, `.entry-time`,
    /// `.held`, `.moves`, `.reports-passed-by`, `.clashes`.
    ///
    /// @param replica the replica
    /// @param environment the venue's configuration
    /// @return the binder
    @Bean
    public MeterBinder aggregationReplicaMeters(final Replica replica, final Environment environment) {
        int shards = environment.getProperty(PREFIX + "shards", Integer.class, 1);
        return registry -> {
            Gauge.builder("aggregation.replica.ready", replica, r -> r.ready() ? 1 : 0).register(registry);
            Gauge.builder("aggregation.replica.stopped", replica, r -> r.stoppedBecause() == null ? 0 : 1)
                    .register(registry);
            Gauge.builder("aggregation.replica.waiting", replica, r -> r.waitingFor() == null ? 0 : 1)
                    .register(registry);
            Gauge.builder("aggregation.replica.incomplete", replica, r -> r.incomplete() ? 1 : 0).register(registry);
            Gauge.builder("aggregation.replica.records", replica, Replica::openRecords).register(registry);
            Gauge.builder("aggregation.replica.moved-instruments", replica, Replica::movedInstruments)
                    .register(registry);
            Gauge.builder("aggregation.replica.checkpoints", replica, Replica::checkpoints).register(registry);
            Gauge.builder("aggregation.replica.checkpoint.bytes", replica, Replica::lastCheckpointBytes)
                    .register(registry);
            Gauge.builder("aggregation.replica.checkpoint.write-millis", replica,
                    r -> r.lastCheckpointNanos() / 1_000_000.0).register(registry);
            for (int shard = 0; shard < shards; shard++) {
                shardMeters(registry, replica, shard);
            }
        };
    }

    private static void shardMeters(final MeterRegistry registry, final Replica replica, final int shard) {
        String tag = Integer.toString(shard);
        Gauge.builder("aggregation.replica.shard.member", replica, r -> r.member(shard)).tag("shard", tag)
                .register(registry);
        Gauge.builder("aggregation.replica.shard.record", replica, r -> {
            OutputRecordingScan.Place place = r.place(shard);
            return place == null ? 0 : place.recordNumber();
        }).tag("shard", tag).register(registry);
        Gauge.builder("aggregation.replica.shard.entry-time", replica, r -> r.lastEntryTime(shard)).tag("shard", tag)
                .register(registry);
        Gauge.builder("aggregation.replica.shard.held", replica, r -> r.held(shard)).tag("shard", tag)
                .register(registry);
        Gauge.builder("aggregation.replica.shard.moves", replica, r -> r.moves(shard)).tag("shard", tag)
                .register(registry);
        Gauge.builder("aggregation.replica.shard.reports-passed-by", replica, r -> r.reportsPassedBy(shard))
                .tag("shard", tag).register(registry);
        Gauge.builder("aggregation.replica.shard.clashes", replica, r -> r.clashes(shard)).tag("shard", tag)
                .register(registry);
    }

    private static String host(final String replayEndpoint) {
        try {
            return ReplicaSettings.hostOf(replayEndpoint);
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(PREFIX + "replay-endpoint: " + e.getMessage(), e);
        }
    }

    private static List<String> list(final String value) {
        return Arrays.stream(value.split(",")).map(String::trim).filter(item -> !item.isEmpty()).toList();
    }

    private static String required(final Environment environment, final String key) {
        String value = environment.getProperty(PREFIX + key, "");
        if (value.isBlank()) {
            throw new IllegalStateException("profile aggregation-replica requires " + PREFIX + key);
        }
        return value;
    }
}
