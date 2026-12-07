/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.eod.BusinessCalendar;

/// T-0599 (ADR 062, section 2): settlement's sources on a matching cluster: one for each shard
/// ([ShardSettlementRecords]), filled by an [OutputFollower] that reads each shard's output recording from its
/// first record. Nothing is read until [#start], which the end-of-day run calls at its start-up, once the gateway
/// has read its state back: a spare that waits for the binding reads and holds nothing.
///
/// Settings (ADR 062, "Settings"): `market.eod.replay-endpoint` (required), `market.eod.archive-response-endpoint`
/// and `market.eod.egress-endpoint` (default: the replay endpoint's host, any port). A shard's members come from
/// its ingress endpoints (`market.transport.matching-channel.cluster.[shard-<n>.]ingress-endpoints`).
///
/// Thread safety: thread-safe.
final class ClusterSettlementSources implements AutoCloseable {

    /// The prefix of settlement's settings.
    static final String PREFIX = "market.eod.";
    private static final String CLUSTER = "market.transport.matching-channel.cluster.";
    private static final Logger LOG = LoggerFactory.getLogger(ClusterSettlementSources.class);
    private static final long WATCH_MILLIS = 100L;

    private final List<ShardSettlementRecords> shards = new ArrayList<>();
    /// Makes the reader of the shards, at [#start]: the settings are read only then (gateway 1's run).
    private final Supplier<Reading> reading;
    private @Nullable Reading follower;
    private @Nullable Thread watcher;
    private volatile boolean closed;

    /// Creates the sources. Nothing is read until [#start].
    ///
    /// @param settings where the follower reads from
    /// @param calendar the venue's business days
    ClusterSettlementSources(final OutputFollower.Settings settings, final BusinessCalendar calendar) {
        this(settings.shards().size(), () -> settings, calendar);
    }

    /// Creates the sources, whose settings are read when they start (review of T-0599: a gateway other than gateway 1
    /// never starts them, and needs no replay endpoint).
    ///
    /// @param shardCount how many shards
    /// @param settings reads where the follower reads from, at [#start]
    /// @param calendar the venue's business days
    ClusterSettlementSources(final int shardCount, final Supplier<OutputFollower.Settings> settings,
            final BusinessCalendar calendar) {
        for (int shard = 0; shard < shardCount; shard++) {
            shards.add(new ShardSettlementRecords(shard, calendar));
        }
        this.reading = () -> Reading.of(new OutputFollower(settings.get(), new OutputFollower.Handler() {
            @Override
            public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                    final int length) {
                shards.get(shard).onRecord(place, buffer, offset, length);
            }

            @Override
            public void startedAt(final int shard, final long firstRecordNumber) {
                shards.get(shard).startedAt(firstRecordNumber);
                if (firstRecordNumber > 1L) {
                    LOG.warn("Shard {}: settlement's recording starts at record {}: a date that needs a record before "
                            + "it is not settled", shard, firstRecordNumber);
                }
            }
        }, "settlement-output-follower"));
    }

    /// Sources over a reader of the shards (a test's), with `shardCount` shards.
    ///
    /// @param readingArg reads the shards
    /// @param shardCount how many shards
    /// @param calendar the venue's business days
    ClusterSettlementSources(final Reading readingArg, final int shardCount, final BusinessCalendar calendar) {
        for (int shard = 0; shard < shardCount; shard++) {
            shards.add(new ShardSettlementRecords(shard, calendar));
        }
        this.reading = () -> readingArg;
    }

    /// What the sources need of the reader of the shards ([OutputFollower]).
    interface Reading extends AutoCloseable {

        /// Starts reading.
        void start();

        /// Whether every shard has once been caught up with.
        ///
        /// @return `true` once it has
        boolean caughtUp();

        /// Why a shard's reader stopped.
        ///
        /// @param shard the shard
        /// @return the error, or `null` while it reads
        @Nullable String failure(int shard);

        @Override
        void close();

        /// The follower as a reading.
        ///
        /// @param follower the follower
        /// @return the reading
        static Reading of(final OutputFollower follower) {
            return new Reading() {
                @Override
                public void start() {
                    follower.start();
                }

                @Override
                public boolean caughtUp() {
                    return follower.caughtUp();
                }

                @Override
                public @Nullable String failure(final int shard) {
                    return follower.failure(shard);
                }

                @Override
                public void close() {
                    follower.close();
                }
            };
        }
    }

    /// Reads the follower's settings.
    ///
    /// @param environment the venue's configuration
    /// @param aeronDirectory the gateway's media driver
    /// @return the settings
    /// @throws IllegalStateException if `market.eod.replay-endpoint` is not set, or an ingress endpoint is not of the
    ///         cluster's port layout
    static OutputFollower.Settings settings(final Environment environment, final String aeronDirectory) {
        return settings(environment, aeronDirectory, "settlement on a matching cluster (market.eod.output-dir with "
                + "market.transport.matching-channel.type=CLUSTER)");
    }

    /// T-0524: reads a follower's settings for a reader of gateway 1 (settlement, audit), from the same keys.
    ///
    /// @param environment the venue's configuration
    /// @param aeronDirectory the gateway's media driver
    /// @param who the reader, for the error
    /// @return the settings
    /// @throws IllegalStateException if `market.eod.replay-endpoint` is not set, or an ingress endpoint is not of the
    ///         cluster's port layout
    static OutputFollower.Settings settings(final Environment environment, final String aeronDirectory,
            final String who) {
        return settings(environment, aeronDirectory, PREFIX, who);
    }

    /// T-0606: a reader's settings under its own prefix (`market.drop-copy.` for the drop-copy role), with the
    /// shards' ingress endpoints as a gateway has them.
    ///
    /// @param environment the venue's configuration
    /// @param aeronDirectory the process's media driver
    /// @param prefix the reader's keys: `replay-endpoint`, `archive-response-endpoint`, `egress-endpoint`
    /// @param who the reader, for the error
    /// @return the settings
    static OutputFollower.Settings settings(final Environment environment, final String aeronDirectory,
            final String prefix, final String who) {
        String replay = environment.getProperty(prefix + "replay-endpoint", "").strip();
        if (replay.isEmpty()) {
            throw new IllegalStateException(who + " requires " + prefix + "replay-endpoint: where the members' "
                    + "archives send its replays, this host and a port (ADR 062, ADR 063, ADR 064)");
        }
        int colon = replay.lastIndexOf(':');
        String anyPort = (colon < 0 ? replay : replay.substring(0, colon)) + ":0";
        int count = environment.getProperty(CLUSTER + "shards", Integer.class, 1);
        List<ShardSource> sources = new ArrayList<>();
        for (int shard = 0; shard < count; shard++) {
            String key = CLUSTER + (shard == 0 ? "" : "shard-" + shard + ".") + "ingress-endpoints";
            try {
                sources.add(ShardSource.ofIngressEndpoints(environment.getProperty(key, "")));
            } catch (final IllegalArgumentException e) {
                throw new IllegalStateException(key + ": " + e.getMessage(), e);
            }
        }
        return new OutputFollower.Settings(sources, aeronDirectory, replay,
                environment.getProperty(prefix + "archive-response-endpoint", anyPort),
                environment.getProperty(prefix + "egress-endpoint", anyPort));
    }

    /// Each shard's records, by shard.
    ///
    /// @return the records
    List<ShardSettlementRecords> shards() {
        return shards;
    }

    /// Starts reading every shard; `caughtUp` is called once, on a thread of its own, when every shard's reader has
    /// read what its member's recording held when it was opened. A shard's reader that stops makes that shard's
    /// day ends fail (settlement answers `FAILED`, naming it), and the gateway goes on.
    ///
    /// @param caughtUp called once every shard has been caught up with
    synchronized void start(final Runnable caughtUp) {
        if (watcher != null || closed) {
            return;
        }
        Reading started = reading.get();
        follower = started;
        started.start();
        Thread watch = new Thread(() -> watch(started, caughtUp), "settlement-output-watch");
        watch.setDaemon(true);
        watcher = watch;
        watch.start();
        LOG.info("Settlement reads every shard's output from its recording's first record ({} shards)", shards.size());
    }

    private void watch(final Reading started, final Runnable caughtUp) {
        boolean told = false;
        while (!closed) {
            for (final ShardSettlementRecords shard : shards) {
                String failure = started.failure(shard.shard());
                if (failure != null) {
                    shard.failed(failure);
                }
            }
            if (!told && started.caughtUp()) {
                told = true;
                LOG.info("Settlement has read every shard's output it found at its start");
                caughtUp.run();
            }
            try {
                TimeUnit.MILLISECONDS.sleep(WATCH_MILLIS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        Reading started = follower;
        if (started != null) {
            started.close();
        }
    }
}
