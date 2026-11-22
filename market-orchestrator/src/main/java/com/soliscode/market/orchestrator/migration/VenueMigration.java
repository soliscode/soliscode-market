/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.migration;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntFunction;
import java.util.function.Predicate;

import com.soliscode.market.api.BookSnapshotProvider;
import com.soliscode.market.api.InstrumentEventStream;

/// ADR 041 (T-0092) — the coordinator's view of a move between shards that the venue carries out
/// (ADR 041, "Migration": pre-copy, then catch up on commands). The session process's migration
/// agent follows the migration record and reports its progress ([MigrationProgress]); this class
/// gives [InstrumentMigrator] that progress through its three hooks:
///
/// - [BookSnapshotProvider]: the source's copy of the instrument has reached the target, at the
///   source command number it was taken at. The copy itself goes from shard to shard, never
///   through the coordinator, so the snapshot's body is empty.
/// - [InstrumentEventStream]: the target's applied source command and its lag behind the source.
///   The source's commands go from shard to shard too: the consumer is not called.
/// - [InstrumentMigrator.CutOver]: once the record says `CUT_OVER`, the agent fences the source and
///   the target takes the instrument; this waits for that.
///
/// Thread safety: stateless apart from its settings.
public final class VenueMigration implements BookSnapshotProvider, InstrumentEventStream, InstrumentMigrator.CutOver {

    private final IntFunction<Optional<MigrationProgress>> progress;
    private final Duration pollInterval;
    private final Duration timeout;

    /// Creates the view.
    ///
    /// @param progressArg reads the venue's progress on an instrument
    /// @param pollIntervalArg how often to read it while waiting
    /// @param timeoutArg how long to wait for the copy to arrive
    public VenueMigration(final IntFunction<Optional<MigrationProgress>> progressArg, final Duration pollIntervalArg,
            final Duration timeoutArg) {
        this.progress = progressArg;
        this.pollInterval = pollIntervalArg;
        this.timeout = timeoutArg;
    }

    @Override
    public Snapshot snapshot(final int instrumentId) {
        MigrationProgress loaded = await(instrumentId, timeout, MigrationProgress::loaded,
            "the copy to reach the target");
        return new Snapshot(instrumentId, loaded.copiedAt(), new byte[0]);
    }

    @Override
    public Subscription subscribe(final int instrumentId, final EventConsumer consumer) {
        return new Subscription() {
            @Override
            public long appliedSeqNum() {
                return progress.apply(instrumentId).map(MigrationProgress::applied).orElse(-1L);
            }

            @Override
            public long lagEventsFromHead() {
                return progress.apply(instrumentId).map(MigrationProgress::lag).orElse(Long.MAX_VALUE);
            }

            @Override
            public void close() {
                // Nothing held: the progress is read from the venue each time.
            }
        };
    }

    @Override
    public void close() {
        // Nothing held.
    }

    @Override
    public void cutOver(final int instrumentId, final Duration cutOverTimeout) {
        await(instrumentId, cutOverTimeout, p -> MigrationProgress.ACTIVE.equals(p.state()),
            "the target shard to take the instrument");
    }

    private MigrationProgress await(final int instrumentId, final Duration limit,
            final Predicate<MigrationProgress> done, final String what) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (true) {
            Optional<MigrationProgress> now = progress.apply(instrumentId);
            if (now.isPresent()) {
                if (MigrationProgress.FAILED.equals(now.get().state())) {
                    throw new IllegalStateException("MIGRATION_FAILED — instrument " + instrumentId + ": "
                        + now.get().error());
                }
                if (done.test(now.get())) {
                    return now.get();
                }
            }
            if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("MIGRATION_TIMEOUT — instrument " + instrumentId + ": waited "
                    + limit + " for " + what + (now.isPresent() ? "; venue reports " + now.get() : ""));
            }
            LockSupport.parkNanos(pollInterval.toNanos());
        }
    }
}
