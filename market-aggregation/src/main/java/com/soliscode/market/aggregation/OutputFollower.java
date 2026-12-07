/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.Aeron;

/// T-0599 (ADR 062, section 2) — follows every shard's output from a member's recording of it, from the recording's
/// first record, for a reader outside the aggregation replicas (settlement). Each shard is read by the replica's
/// rule ([ShardReader]: the highest member that is not the leader, whose archive answers and whose recording holds
/// the place), without the log: the records come without their entries.
///
/// A shard's reader that meets an error of the recording itself (another log, a place ahead of a fork) stops, and
/// [#failure] says why; the other shards are read on, and the process goes on.
///
/// Thread safety: the records are given on the follower's own thread; the queries may be called from any thread.
public final class OutputFollower implements AutoCloseable {

    /// Receives each shard's records, on the follower's thread.
    public interface Handler {

        /// One output record of a shard.
        ///
        /// @param shard the shard
        /// @param place the record's identity
        /// @param buffer the record, valid only during the call
        /// @param offset where it starts
        /// @param length its length
        void onRecord(int shard, Place place, DirectBuffer buffer, int offset, int length);

        /// A shard's reader opened its first recording.
        ///
        /// @param shard the shard
        /// @param firstRecordNumber the number of the recording's first record, 0 if it holds none
        void startedAt(int shard, long firstRecordNumber);

        /// T-0524 (ADR 063, section 1, rule 4): a shard's reader took up at a fork that its place was past,
        /// because the consumer's rules list the fork. Nothing by default.
        ///
        /// @param shard the shard
        /// @param reached the reader's place, past the fork's restore boundary
        /// @param fork the fork's record, which is given next
        /// @param boundary the fork's restore boundary
        default void tookUpAtFork(final int shard, final Place reached, final Place fork, final long boundary) {
        }
    }

    /// T-0524 (ADR 063, section 1): a consumer's rules for every shard's reader.
    ///
    /// @param startPlaces the place to start after in a shard's log, by shard and the log's first incarnation:
    ///        `null` from the recording's first record
    /// @param stopWhenBehind whether a shard's reader stops, rather than waits, when every member that is not the
    ///        leader answers and starts after its place (R8)
    /// @param takeUpAt the forks, by shard and the incarnation they start, at which a reader takes up in place of
    ///        stopping (the operator's `market.output.resume-after-fork`)
    public record Rules(StartPlaces startPlaces, boolean stopWhenBehind, ForkList takeUpAt) {

        /// Settlement's: from the first record, waiting when behind, never past a fork.
        public static final Rules FROM_THE_FIRST = new Rules((shard, firstIncarnation) -> null, false,
                (shard, incarnation) -> false);
    }

    /// T-0524: the places a consumer saved.
    @FunctionalInterface
    public interface StartPlaces {

        /// The place to start after in a shard's log.
        ///
        /// @param shard the shard
        /// @param firstIncarnation the log's first incarnation
        /// @return the place, or `null` to start at the recording's first record
        @Nullable Place place(int shard, long firstIncarnation);
    }

    /// T-0524: the forks a reader takes up at.
    @FunctionalInterface
    public interface ForkList {

        /// Whether a fork is listed.
        ///
        /// @param shard the shard
        /// @param incarnation the incarnation the fork starts
        /// @return whether a reader takes up at it
        boolean listed(int shard, long incarnation);

        /// The forks of the setting `market.output.resume-after-fork`: `<shard>:<incarnation in hex>`, comma-separated.
        ///
        /// @param setting the setting's value, empty for none
        /// @return the list
        /// @throws IllegalArgumentException if an item is not of that form
        static ForkList parse(final String setting) {
            java.util.Set<String> listed = new java.util.HashSet<>();
            for (final String item : setting.split(",")) {
                String fork = item.strip();
                if (fork.isEmpty()) {
                    continue;
                }
                int colon = fork.indexOf(':');
                try {
                    int shard = Integer.parseInt(fork.substring(0, colon));
                    long incarnation = Long.parseUnsignedLong(fork.substring(colon + 1), 16);
                    listed.add(shard + ":" + incarnation);
                } catch (final RuntimeException e) {
                    throw new IllegalArgumentException("market.output.resume-after-fork: '" + fork + "' is not "
                            + "<shard>:<incarnation in hex>", e);
                }
            }
            return (shard, incarnation) -> listed.contains(shard + ":" + incarnation);
        }
    }

    /// Where the follower reads from, and where its replays and answers come.
    ///
    /// @param shards the shards, by shard number
    /// @param aeronDirectory the media driver
    /// @param replayEndpoint where the members' archives send replays: this host and a port
    /// @param archiveResponseEndpoint where the archives answer
    /// @param egressEndpoint where the shards' clusters answer the leader watch
    public record Settings(List<ShardSource> shards, String aeronDirectory, String replayEndpoint,
            String archiveResponseEndpoint, String egressEndpoint) {

        /// Copies the shards.
        public Settings {
            shards = List.copyOf(shards);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(OutputFollower.class);
    private static final long IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    /// Not read: the follower reads no log.
    private static final Duration NO_LOG = Duration.ZERO;

    private final Settings settings;
    private final Rules rules;
    private final Handler handler;
    private final Thread thread;
    private final AtomicReferenceArray<@Nullable Place> places;
    private final AtomicReferenceArray<@Nullable String> failures;
    private final boolean[] caughtUp;
    private volatile boolean stopping;
    private @Nullable List<@Nullable ShardReader> polled;
    private volatile boolean allCaughtUp;
    private @Nullable Aeron aeron;
    private @Nullable LeaderWatch watch;

    /// Creates the follower. It reads nothing until [#start].
    ///
    /// @param settingsArg where it reads from
    /// @param handlerArg receives the records
    /// @param threadName its thread's name
    public OutputFollower(final Settings settingsArg, final Handler handlerArg, final String threadName) {
        this(settingsArg, Rules.FROM_THE_FIRST, handlerArg, threadName);
    }

    /// T-0524: creates a follower with a consumer's rules. It reads nothing until [#start] or [#startPolled].
    ///
    /// @param settingsArg where it reads from
    /// @param rulesArg the consumer's rules
    /// @param handlerArg receives the records
    /// @param threadName its thread's name, if it runs one ([#start])
    public OutputFollower(final Settings settingsArg, final Rules rulesArg, final Handler handlerArg,
            final String threadName) {
        this.settings = settingsArg;
        this.rules = rulesArg;
        this.handler = handlerArg;
        this.places = new AtomicReferenceArray<>(settingsArg.shards().size());
        this.failures = new AtomicReferenceArray<>(settingsArg.shards().size());
        this.caughtUp = new boolean[settingsArg.shards().size()];
        this.thread = new Thread(this::run, threadName);
        this.thread.setDaemon(true);
    }

    /// Starts reading every shard.
    public void start() {
        connect();
        thread.start();
    }

    /// T-0524 (ADR 063, section 1, rule 1): starts the follower without a thread of its own: its owner's thread
    /// reads by calling [#poll], and the records are given on that thread.
    public void startPolled() {
        connect();
        Aeron client = aeron;
        if (client != null) {
            polled = readers(client);
        }
    }

    /// T-0524: reads what has arrived on every shard, on the caller's thread ([#startPolled]).
    ///
    /// @return how much work was done; 0 lets the caller idle
    public int poll() {
        List<@Nullable ShardReader> readers = polled;
        return readers == null ? 0 : turn(readers);
    }

    private void connect() {
        this.aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(settings.aeronDirectory())
                .errorHandler(error -> LOG.error("The output follower's Aeron client reports an error", error)));
        this.watch = new LeaderWatch(settings.shards(), settings.aeronDirectory(), settings.egressEndpoint());
    }

    private List<@Nullable ShardReader> readers(final Aeron client) {
        List<@Nullable ShardReader> readers = new ArrayList<>();
        ShardReader.Endpoints endpoints = new ShardReader.Endpoints(settings.replayEndpoint(),
                settings.archiveResponseEndpoint(), NO_LOG, false);
        for (int shard = 0; shard < settings.shards().size(); shard++) {
            int number = shard;
            ShardReader.Rules shardRules = new ShardReader.Rules(
                    firstIncarnation -> rules.startPlaces().place(number, firstIncarnation), rules.stopWhenBehind(),
                    incarnation -> rules.takeUpAt().listed(number, incarnation),
                    (reached, fork, boundary) -> handler.tookUpAtFork(number, reached, fork, boundary));
            readers.add(new ShardReader(shard, settings.shards().get(shard), client, endpoints, shardRules,
                () -> leader(number), () -> places.get(number),
                (place, buffer, offset, length, entry) -> {
                    handler.onRecord(number, place, buffer, offset, length);
                    places.set(number, place);
                }, handler::startedAt));
        }
        return readers;
    }

    private void run() {
        Aeron client = aeron;
        if (client == null) {
            return;
        }
        List<@Nullable ShardReader> readers = readers(client);
        try {
            while (!stopping) {
                int work = turn(readers);
                if (work == 0) {
                    LockSupport.parkNanos(IDLE_NANOS);
                }
            }
        } finally {
            readers.forEach(CloseHelper::quietClose);
        }
    }

    private int turn(final List<@Nullable ShardReader> readers) {
        int work = 0;
        boolean all = true;
        long now = System.nanoTime();
        for (int shard = 0; shard < readers.size(); shard++) {
            ShardReader reader = readers.get(shard);
            if (reader == null) {
                all = false;
                continue;
            }
            try {
                work += reader.doWork(now);
                caughtUp[shard] |= reader.caughtUp();
                all &= caughtUp[shard];
            } catch (final RuntimeException e) {
                failures.set(shard, String.valueOf(e.getMessage()));
                LOG.error("Shard {}: the output follower stops reading it: {}", shard, e.getMessage(), e);
                CloseHelper.quietClose(reader);
                readers.set(shard, null);
                all = false;
            }
        }
        allCaughtUp |= all;
        return work;
    }

    private int leader(final int shard) {
        LeaderWatch watching = watch;
        return watching == null ? LeaderWatch.UNKNOWN : watching.leader(shard);
    }

    /// Whether every shard's reader has once read what its member's recording held when it was opened.
    ///
    /// @return `true` once every shard has been caught up with
    public boolean caughtUp() {
        return allCaughtUp;
    }

    /// Why a shard's reader stopped.
    ///
    /// @param shard the shard
    /// @return the error, or `null` while it reads
    public @Nullable String failure(final int shard) {
        return failures.get(shard);
    }

    /// The place of the last record given for a shard.
    ///
    /// @param shard the shard
    /// @return the place, or `null` if none yet
    public @Nullable Place place(final int shard) {
        return places.get(shard);
    }

    @Override
    public void close() {
        stopping = true;
        List<@Nullable ShardReader> readers = polled;
        if (readers != null) {
            readers.forEach(CloseHelper::quietClose);
            polled = null;
        }
        if (thread.isAlive()) {
            try {
                thread.join(TimeUnit.SECONDS.toMillis(5));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        CloseHelper.quietClose(watch);
        CloseHelper.quietClose(aeron);
    }
}
