/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import org.agrona.collections.IntHashSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.BlockStates;
import com.soliscode.market.aggregation.OrderRecords;
import com.soliscode.market.aggregation.ReadBackState;
import com.soliscode.market.aggregation.Replica;
import com.soliscode.market.aggregation.Totals;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.session.BreachDecider;
import com.soliscode.market.session.BreachLevelLists;
import com.soliscode.market.session.BreachReports;
import com.soliscode.market.session.BreachState;
import com.soliscode.market.session.LogBlocks;

/// T-0588 (ADR 060, sections 2 to 4) — the deciding replica's step on the replica's applying thread:
/// it tells the worker ([DeciderWorker]) whether the replica is ready and which fence records of
/// producer 4094 it has read, and, while this replica holds the lease with every epoch open, decides.
///
/// **The take-up:** once the holding has an epoch in every shard and the replica's place in every
/// shard is at or past the holding's fence record there, a new [BreachDecider] takes up the shards'
/// states from the replica's tables ([BlockStates]); every state the old holder had applied is before
/// those fence records. Each turn after, it applies the pending releases of shard 0 that it has not
/// applied yet (every one at the take-up) and ticks the decider. A holding that ends drops the
/// decider; the next one starts a new decider.
///
/// Thread safety: the replica's applying thread only.
final class ReplicaDecider implements Replica.Step {

    private static final Logger LOG = LoggerFactory.getLogger(ReplicaDecider.class);

    /// A firm's limits and the firms to evaluate, as the replica's process resolves them.
    interface Limits {
        /// The firm's resolved limit now.
        ///
        /// @param firm the firm
        /// @param limit the limit
        /// @return the limit; 0 or less for none
        long limit(int firm, BreachLimit limit);

        /// The firms of the reference data.
        ///
        /// @return their ids
        int[] firms();
    }

    private final DeciderWorker worker;
    private final BreachLevelLists lists;
    private final Limits limits;
    private final int shards;
    private final long resendNanos;
    private final AtomicLong takeUps = new AtomicLong();
    /// The counts of the holdings that ended, by the action's wire value.
    private final AtomicLongArray setBefore = new AtomicLongArray(BreachAction.values().length);
    private final AtomicLongArray releasedBefore = new AtomicLongArray(BreachAction.values().length);
    /// Guards the retirement of a holding's counts and their reading.
    private final Object counts = new Object();
    private final ReplicaReports reports = new ReplicaReports();
    private final ReplicaTotals totals = new ReplicaTotals();
    private @Nullable BreachDecider decider;
    /// A holding whose step failed: no decider is made under it again; the worker gives it up.
    private long failed;
    private volatile @Nullable BreachDecider published;
    private long holding;

    /// Creates the step.
    ///
    /// @param workerArg the decider's thread
    /// @param listsArg the levels' lists
    /// @param limitsArg the firms' limits
    /// @param shardsArg the number of shards
    /// @param resendNanosArg how long a shard is given to report a state before it is sent it again
    ReplicaDecider(final DeciderWorker workerArg, final BreachLevelLists listsArg, final Limits limitsArg,
            final int shardsArg, final long resendNanosArg) {
        this.worker = workerArg;
        this.lists = listsArg;
        this.limits = limitsArg;
        this.shards = shardsArg;
        this.resendNanos = resendNanosArg;
    }

    @Override
    public void step(final OrderRecords state, final long now, final boolean ready) {
        worker.stepped(now);
        try {
            decide(state, ready);
        } catch (final RuntimeException e) {
            // A fault here must not leave the lease held by a replica that does not decide.
            LOG.error("Breach levels: the decider's step failed; this replica gives up the deciding lease", e);
            dropDecider();
            failed = holding;
            worker.abandon();
        }
    }

    private void decide(final OrderRecords state, final boolean ready) {
        reports.state = state;
        totals.state = state;
        worker.replicaReady(ready);
        ReadBackState readBack = state.readBack();
        for (int shard = 0; shard < shards; shard++) {
            ReadBackState.Producer producer = readBack.producerOf(shard, DeciderWorker.PRODUCER_ID);
            if (producer != null && producer.fenceEpoch() != 0) {
                worker.fenceEpochSeen(shard, producer.fenceEpoch());
            }
        }
        long current = worker.holding();
        if (current != holding) {
            if (decider != null) {
                LOG.warn("Breach levels: this replica's holding {} as the decider has ended", holding);
            }
            dropDecider();
            holding = current;
        }
        if (current == 0L || current == failed) {
            return;
        }
        BreachDecider d = decider;
        if (d == null) {
            if (!pastFences(state)) {
                return;
            }
            d = new BreachDecider(lists, reports, shards, new Sender(worker, current), totals,
                    () -> firms(state), System::nanoTime, resendNanos);
            d.start();
            decider = d;
            published = d;
            takeUps.incrementAndGet();
            LOG.warn("Breach levels: this replica decides (holding {}); it took up the shards' states", current);
        }
        for (final Map.Entry<BlockStates.ReleaseKey, Long> release : state.blockStates().pendingReleases()
                .entrySet()) {
            BlockStates.ReleaseKey key = release.getKey();
            if (release.getValue() > d.releaseApplied(key.firm(), key.limit())) {
                d.applyRelease(key.firm(), key.limit(), release.getValue());
            }
        }
        d.tick(0L);
    }

    /// Ends this replica's decider, keeping its counts: under the counts' lock, so that a reading of them never
    /// counts the decider twice (Codex's branch review).
    private void dropDecider() {
        synchronized (counts) {
            retire();
        }
    }

    private void retire() {
        BreachDecider d = decider;
        if (d != null) {
            for (final BreachAction action : BreachAction.values()) {
                setBefore.addAndGet(action.wireValue(), d.setCount(action));
                releasedBefore.addAndGet(action.wireValue(), d.releasedCount(action));
            }
        }
        decider = null;
        published = null;
    }

    /// The levels set under an action while this replica decided, over every holding since the start.
    ///
    /// @param action the level's action
    /// @return the count
    long setCount(final BreachAction action) {
        synchronized (counts) {
            BreachDecider d = published;
            return setBefore.get(action.wireValue()) + (d == null ? 0L : d.setCount(action));
        }
    }

    /// The levels released under an action while this replica decided, over every holding since the
    /// start.
    ///
    /// @param action the level's action
    /// @return the count
    long releasedCount(final BreachAction action) {
        synchronized (counts) {
            BreachDecider d = published;
            return releasedBefore.get(action.wireValue()) + (d == null ? 0L : d.releasedCount(action));
        }
    }

    /// Whether the replica's place in every shard is at or past the holding's fence record there.
    private boolean pastFences(final OrderRecords state) {
        for (int shard = 0; shard < shards; shard++) {
            long fence = worker.fenceRecord(shard);
            Place place = state.place(shard);
            if (fence == 0L || place == null || place.recordNumber() < fence) {
                return false;
            }
        }
        return true;
    }

    /// The firms to evaluate: those of the reference data, those with a list of their own and those
    /// with a totals row (the decider adds those it holds a state of).
    private int[] firms(final OrderRecords state) {
        IntHashSet all = new IntHashSet();
        for (final int firm : limits.firms()) {
            all.add(firm);
        }
        for (final Integer firm : lists.firmsWithOwnLists()) {
            all.add(firm);
        }
        for (final Totals.FirmKey key : state.totals().firms().keySet()) {
            all.add(key.firm());
        }
        int[] array = new int[all.size()];
        IntHashSet.IntIterator values = all.iterator();
        for (int i = 0; i < array.length; i++) {
            array[i] = values.nextValue();
        }
        return array;
    }

    /// The decider while this replica decides, for the gauges and counters (any thread).
    ///
    /// @return the decider, or `null`
    @Nullable BreachDecider decider() {
        return published;
    }

    /// How many times this replica took up the shards' states as the decider.
    ///
    /// @return the count
    long takeUps() {
        return takeUps.get();
    }

    /// Sends a state through the worker, under the holding it was decided in.
    private record Sender(DeciderWorker worker, long holding) implements BreachDecider.Sender {
        @Override
        public boolean send(final int shard, final int firm, final BreachLimit limit, final BreachState state) {
            return send(shard, firm, limit, state, 0L);
        }

        @Override
        public boolean send(final int shard, final int firm, final BreachLimit limit, final BreachState state,
                final long releaseReflected) {
            return worker.offer(holding, shard, BreachDecision.command(firm, limit, state, releaseReflected));
        }
    }

    /// The shards' reports, from the replica's tables.
    private static final class ReplicaReports implements BreachReports {
        private @Nullable OrderRecords state;

        private BlockStates states() {
            OrderRecords s = state;
            if (s == null) {
                throw new IllegalStateException("read before the replica's first step");
            }
            return s.blockStates();
        }

        @Override
        public List<LogBlocks.ShardBreach> breaches() {
            List<LogBlocks.ShardBreach> all = new ArrayList<>();
            for (final Map.Entry<BlockStates.BreachKey, BlockStates.Breach> row : states().breaches().entrySet()) {
                BlockStates.BreachKey key = row.getKey();
                all.add(new LogBlocks.ShardBreach(key.shard(), key.firm(), key.limit(), breach(row.getValue())));
            }
            return all;
        }

        @Override
        public LogBlocks.@Nullable Breach breachOf(final int shard, final int firm, final BreachLimit limit) {
            BlockStates.Breach row = states().breaches().get(new BlockStates.BreachKey(shard, firm, limit));
            return row == null ? null : breach(row);
        }

        @Override
        public long breachRecords(final int shard, final int firm, final BreachLimit limit) {
            return states().lastBreachRecord(new BlockStates.BreachKey(shard, firm, limit));
        }

        @Override
        public long releaseReflected(final int shard, final int firm, final BreachLimit limit) {
            return states().lastReleaseReflected(new BlockStates.BreachKey(shard, firm, limit));
        }

        private LogBlocks.Breach breach(final BlockStates.Breach row) {
            return new LogBlocks.Breach(row.bits(), row.action(), row.gapNanos(), row.operatorLimit(), row.digest(),
                    row.latestRecord(), row.refusingSince());
        }
    }

    /// A firm's total, summed over every producer's row of the replica's totals, and its limit.
    private final class ReplicaTotals implements BreachDecider.Totals {
        private @Nullable OrderRecords state;

        @Override
        public long total(final int firm, final BreachLimit limit) {
            OrderRecords s = state;
            if (s == null) {
                return 0L;
            }
            NavigableMap<Totals.FirmKey, Totals.Values> rows = s.totals().firms().subMap(
                    new Totals.FirmKey(firm, Integer.MIN_VALUE), true,
                    new Totals.FirmKey(firm, Integer.MAX_VALUE), true);
            long sum = 0L;
            for (final Totals.Values values : rows.values()) {
                sum += limit == BreachLimit.FIRM_OPEN_EXPOSURE ? values.first() : values.second();
            }
            return sum;
        }

        @Override
        public long limit(final int firm, final BreachLimit limit) {
            return limits.limit(firm, limit);
        }
    }
}
