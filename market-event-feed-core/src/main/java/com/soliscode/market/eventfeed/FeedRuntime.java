/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.eventfeed.checkpoint.Checkpoint;
import com.soliscode.market.eventfeed.checkpoint.CheckpointStore;
import com.soliscode.market.eventfeed.checkpoint.NoCheckpointStore;
import com.soliscode.market.eventfeed.source.FeedSource;
import com.soliscode.market.eventfeed.source.OpenResult;

/// The feed's single-threaded runtime loop (ADR-037 §1, §2, §4): drives each
/// read-only [FeedSource] into its [Projection]s, which emit to one [FeedSink].
///
/// Per [#doWork] cycle, for each source in registration order: open it if its
/// venue queue now exists (resuming from the checkpoint, or cold-starting /
/// resynchronising on a gap), then poll up to `maxRecordsPerCycle` records
/// **while the sink can accept** — so a slow or unavailable output makes the
/// feed lag instead of losing output, and never back-pressures the venue
/// (rule I-5). Every checkpoint interval it asks the sink to [FeedSink#commit]
/// and saves the positions only if the commit succeeds; every status interval
/// it publishes the `feed-status` row.
///
/// A projection that throws on a record is logged and counted
/// (`projectionErrors` on `feed-status`) and the record is skipped, so one bad
/// record cannot wedge the feed.
///
/// Drive it either with [#run] on a dedicated thread, or by calling
/// [#doWork] from a host's own loop or a test.
///
/// Thread safety: [#doWork], [#run] and [#close] must be called from one
/// thread; [#stop] and [#latestStatus] are safe from any thread.
public final class FeedRuntime implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(FeedRuntime.class);

    private final List<SourceBinding<?>> bindings;
    private final FeedSink sink;
    private final CheckpointStore checkpointStore;
    private final LongSupplier clock;
    private final long checkpointIntervalMillis;
    private final long statusIntervalMillis;
    private final int maxRecordsPerCycle;
    private final long idleParkNanos;
    private final Map<String, Long> positions;
    private final List<StatefulProjection> stateful;

    private Map<String, Long> lastSaved;
    /// T-0617: a source started again from its first record since the last save, so the state must be saved even
    /// if every position comes back to its saved value (a new log read to the same record number).
    private boolean restarted;
    private long lastCommitAttemptMillis;
    private long lastCommitMillis;
    private long lastStatusMillis;
    private long projectionErrors;
    private long statusSeq;
    private volatile boolean running;
    private volatile @Nullable FeedStatus latest;

    private FeedRuntime(final Builder builder) {
        List<SourceBinding<?>> bound = new ArrayList<>(builder.pending.size());
        for (final PendingSource<?> pendingSource : builder.pending) {
            bound.add(bind(pendingSource));
        }
        this.bindings = List.copyOf(bound);
        this.sink = Objects.requireNonNull(builder.sink, "sink");
        this.checkpointStore = builder.checkpointStore;
        this.clock = builder.clock;
        this.checkpointIntervalMillis = builder.checkpointIntervalMillis;
        this.statusIntervalMillis = builder.statusIntervalMillis;
        this.maxRecordsPerCycle = builder.maxRecordsPerCycle;
        this.idleParkNanos = builder.idleParkNanos;
        Checkpoint checkpoint = checkpointStore.load();
        this.positions = new HashMap<>(checkpoint.positions());
        this.lastSaved = Map.copyOf(positions);
        this.stateful = List.copyOf(builder.stateful);
        restoreStates(checkpoint);
        long now = clock.getAsLong();
        this.lastCommitAttemptMillis = now;
        this.lastStatusMillis = now - statusIntervalMillis;
    }

    /// Returns a new builder.
    ///
    /// @return a new builder
    public static Builder builder() {
        return new Builder();
    }

    private <R> SourceBinding<R> bind(final PendingSource<R> pendingSource) {
        return new SourceBinding<>(pendingSource.source(), pendingSource.projections());
    }

    /// Runs one cycle: open/poll every source, then commit and publish status
    /// when their intervals have elapsed.
    ///
    /// @return the number of source records consumed (0 = idle)
    public int doWork() {
        long now = clock.getAsLong();
        int work = 0;
        for (final SourceBinding<?> binding : bindings) {
            work += binding.pump();
            binding.tick(now);
        }
        if (now - lastCommitAttemptMillis >= checkpointIntervalMillis) {
            commit(now);
        }
        if (now - lastStatusMillis >= statusIntervalMillis) {
            publishStatus(now);
        }
        return work;
    }

    /// Runs [#doWork] until [#stop], parking briefly when idle, then closes.
    public void run() {
        running = true;
        try {
            while (running) {
                if (doWork() == 0) {
                    LockSupport.parkNanos(idleParkNanos);
                }
            }
        } finally {
            close();
        }
    }

    /// Asks [#run] to finish after its current cycle. Safe from any thread.
    public void stop() {
        running = false;
    }

    /// The most recently published status, readable from any thread (e.g. by
    /// an output's metrics bridge). `null` until the first status is published.
    ///
    /// @return the latest status, or `null`
    public @Nullable FeedStatus latestStatus() {
        return latest;
    }

    /// Samples the current status on the feed thread (does not publish it).
    ///
    /// @return the current status
    public FeedStatus status() {
        List<SourceStatus> sources = new ArrayList<>(bindings.size());
        for (final SourceBinding<?> binding : bindings) {
            sources.add(binding.status());
        }
        return new FeedStatus(sources, sink.canAccept(), lastCommitMillis, projectionErrors, statusSeq,
                clock.getAsLong());
    }

    /// Makes a final commit/checkpoint attempt and closes every source.
    @Override
    public void close() {
        commit(clock.getAsLong());
        for (final SourceBinding<?> binding : bindings) {
            binding.source.close();
        }
    }

    private void commit(final long now) {
        lastCommitAttemptMillis = now;
        for (final SourceBinding<?> binding : bindings) {
            binding.recordPosition();
        }
        if (!sink.commit()) {
            return;
        }
        lastCommitMillis = now;
        if (restarted || !positions.equals(lastSaved)) {
            Map<String, byte[]> states = new HashMap<>();
            for (final StatefulProjection projection : stateful) {
                states.put(projection.stateKey(), projection.saveState());
            }
            checkpointStore.save(new Checkpoint(positions, states));
            lastSaved = Map.copyOf(positions);
            restarted = false;
        }
    }

    /// T-0197: restores each stateful projection saved with the checkpoint. A source that then opens
    /// cold or with a gap resets its projections, discarding it.
    private void restoreStates(final Checkpoint checkpoint) {
        for (final StatefulProjection projection : stateful) {
            byte[] state = checkpoint.states().get(projection.stateKey());
            if (state == null) {
                continue;
            }
            try {
                projection.restoreState(state);
            } catch (final RuntimeException e) {
                projectionErrors++;
                LOG.error("projection state {} could not be restored; it starts empty", projection.stateKey(), e);
            }
        }
    }

    private void publishStatus(final long now) {
        lastStatusMillis = now;
        statusSeq++;
        FeedStatus status = status();
        latest = status;
        sink.upsert(FeedSink.FEED_STATUS_ENTITY, FeedStatus.ROW_KEY, status.toRow());
    }

    /// One source and the projections fed from it.
    private final class SourceBinding<R> {

        private final FeedSource<R> source;
        private final List<Projection<? super R>> projections;
        private final FeedSource.RecordHandler<R> handler = this::dispatch;
        private boolean gap;

        private SourceBinding(final FeedSource<R> sourceArg, final List<Projection<? super R>> projectionsArg) {
            this.source = sourceArg;
            this.projections = List.copyOf(projectionsArg);
        }

        private int pump() {
            if (!source.isOpen() && !open()) {
                return 0;
            }
            int consumed = 0;
            while (consumed < maxRecordsPerCycle && sink.canAccept() && source.poll(handler)) {
                consumed++;
            }
            return consumed;
        }

        private boolean open() {
            long resumeAfter = positions.getOrDefault(source.name(), FeedSource.NO_POSITION);
            OpenResult result = source.tryOpen(resumeAfter);
            switch (result) {
                case NOT_PRESENT -> {
                    return false;
                }
                case GAP -> {
                    gap = true;
                    positions.remove(source.name());
                    LOG.warn("source {}: checkpointed index {} no longer exists; resynchronising from the "
                            + "first retained record", source.name(), resumeAfter);
                    reset(result);
                }
                case COLD_START -> reset(result);
                case RESUMED -> {
                    // resume in place; projections keep their state
                }
                default -> throw new IllegalStateException("unexpected open result " + result);
            }
            return true;
        }

        private void reset(final OpenResult reason) {
            restarted = true;
            for (final Projection<? super R> projection : projections) {
                try {
                    projection.onSourceReset(reason, sink);
                } catch (final RuntimeException e) {
                    projectionErrors++;
                    LOG.error("source {}: projection {} failed on {}", source.name(), projection, reason, e);
                }
            }
        }

        private void dispatch(final R record, final long index) {
            for (final Projection<? super R> projection : projections) {
                try {
                    projection.onRecord(record, index, sink);
                } catch (final RuntimeException e) {
                    projectionErrors++;
                    LOG.error("source {}: projection {} failed on index {}; record skipped", source.name(),
                            projection, index, e);
                }
            }
        }

        private void tick(final long nowMillis) {
            for (final Projection<? super R> projection : projections) {
                try {
                    projection.onTick(nowMillis, sink);
                } catch (final RuntimeException e) {
                    projectionErrors++;
                    LOG.error("source {}: projection {} failed on tick", source.name(), projection, e);
                }
            }
        }

        private void recordPosition() {
            if (!source.isOpen()) {
                return;
            }
            long position = source.position();
            if (position == FeedSource.NO_POSITION) {
                positions.remove(source.name());
            } else {
                positions.put(source.name(), position);
            }
        }

        private SourceStatus status() {
            return new SourceStatus(source.name(), source.isOpen(), source.position(), source.lag(), gap);
        }
    }

    /// Builds a [FeedRuntime].
    public static final class Builder {

        private final List<PendingSource<?>> pending = new ArrayList<>();
        private @Nullable FeedSink sink;
        private CheckpointStore checkpointStore = new NoCheckpointStore();
        private final List<StatefulProjection> stateful = new ArrayList<>();
        private LongSupplier clock = System::currentTimeMillis;
        private long checkpointIntervalMillis = TimeUnit.SECONDS.toMillis(1);
        private long statusIntervalMillis = TimeUnit.SECONDS.toMillis(1);
        private int maxRecordsPerCycle = 256;
        private long idleParkNanos = TimeUnit.MILLISECONDS.toNanos(1);
        private boolean built;

        private Builder() {
        }

        /// Returns this builder.
        ///
        /// @param sinkArg the output to emit to (required)
        /// @return this builder
        public Builder sink(final FeedSink sinkArg) {
            this.sink = sinkArg;
            return this;
        }

        /// T-0197: adds projections whose state is saved with the checkpoint.
        ///
        /// @param projections the stateful projections
        /// @return this builder
        public Builder stateful(final List<? extends StatefulProjection> projections) {
            this.stateful.addAll(projections);
            return this;
        }

        /// Returns this builder.
        ///
        /// @param store where positions are saved (default: none — every start
        ///        is a cold start)
        /// @return this builder
        public Builder checkpointStore(final CheckpointStore store) {
            this.checkpointStore = store;
            return this;
        }

        /// Returns this builder.
        ///
        /// @param clockArg epoch-millis clock (default: system clock)
        /// @return this builder
        public Builder clock(final LongSupplier clockArg) {
            this.clock = clockArg;
            return this;
        }

        /// Returns this builder.
        ///
        /// @param millis how often to commit the output and checkpoint (default 1 s)
        /// @return this builder
        public Builder checkpointIntervalMillis(final long millis) {
            this.checkpointIntervalMillis = requirePositive(millis, "checkpointIntervalMillis");
            return this;
        }

        /// Returns this builder.
        ///
        /// @param millis how often to publish `feed-status` (default 1 s)
        /// @return this builder
        public Builder statusIntervalMillis(final long millis) {
            this.statusIntervalMillis = requirePositive(millis, "statusIntervalMillis");
            return this;
        }

        /// Returns this builder.
        ///
        /// @param max records polled per source per cycle (default 256)
        /// @return this builder
        public Builder maxRecordsPerCycle(final int max) {
            this.maxRecordsPerCycle = (int) requirePositive(max, "maxRecordsPerCycle");
            return this;
        }

        /// Returns this builder.
        ///
        /// @param nanos how long [FeedRuntime#run] parks when a cycle did no
        ///        work (default 1 ms)
        /// @return this builder
        public Builder idleParkNanos(final long nanos) {
            this.idleParkNanos = requirePositive(nanos, "idleParkNanos");
            return this;
        }

        /// Registers a source and the projections fed from it. Sources are
        /// polled in registration order; names must be unique.
        ///
        /// @param source the source
        /// @param projections its projections, invoked in order per record
        /// @param <R> the source's record type
        /// @return this builder
        public <R> Builder source(final FeedSource<R> source, final List<? extends Projection<? super R>> projections) {
            if (built) {
                throw new IllegalStateException("builder already used");
            }
            for (final PendingSource<?> existing : pending) {
                if (existing.source().name().equals(source.name())) {
                    throw new IllegalArgumentException("duplicate source name " + source.name());
                }
            }
            pending.add(new PendingSource<>(source, List.copyOf(projections)));
            return this;
        }

        /// Returns the runtime.
        ///
        /// @return the runtime
        public FeedRuntime build() {
            if (built) {
                throw new IllegalStateException("builder already used");
            }
            built = true;
            return new FeedRuntime(this);
        }

        private static long requirePositive(final long value, final String what) {
            if (value <= 0) {
                throw new IllegalArgumentException(what + " must be > 0: " + value);
            }
            return value;
        }
    }

    /// A registered-but-not-yet-bound source (bindings need the runtime).
    ///
    /// @param source the source
    /// @param projections its projections
    /// @param <R> the record type
    private record PendingSource<R>(FeedSource<R> source, List<Projection<? super R>> projections) {
    }
}
