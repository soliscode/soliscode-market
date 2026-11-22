/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;
import java.util.concurrent.atomic.AtomicLongArray;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.cluster.ClusterSessionTransport;
import com.soliscode.market.session.ReplicaRouting;

/// T-0269 (ADR 043) — the routing of an order-entry spare's outbound event poller. Until it takes
/// over, it follows its active: an event of the matching cluster's output streams is routed once
/// the active's journal says the active has reported it ([#reported]), and routing only updates
/// the order contexts. When it takes over ([#takeOver]), every event is routed and reported; one
/// past where the active's journal ended, and not past the takeover's fence ([#awaitDrained]),
/// may already have been reported by the active, and its report is marked `PossResend=Y`.
///
/// It also tells the takeover when the poller has routed every event up to a record of each shard
/// ([#awaitDrained]), which it checks on the poller's thread.
///
/// Thread safety: [#admit], [#following], [#uncertain] and [#onPolled] on the poller thread;
/// [#reported] on the journal follower's; [#takeOver] and [#awaitDrained] on the takeover's.
public final class FollowingRouting implements ReplicaRouting {

    private final AtomicLongArray reported;
    private final long[] takenOverAt;
    private final List<ClusterSessionTransport> shards;
    private volatile boolean following = true;
    private volatile long @Nullable [] drainTargets;
    private volatile boolean drained;

    /// Creates the routing, following.
    ///
    /// @param shardsArg each shard's transport, by shard index
    public FollowingRouting(final List<ClusterSessionTransport> shardsArg) {
        this.shards = shardsArg;
        this.reported = new AtomicLongArray(Math.max(1, shardsArg.size()));
        this.takenOverAt = new long[reported.length()];
    }

    /// The active has reported an event and every one of its shard before it.
    ///
    /// @param streamEventId the event's stream id
    public void reported(final long streamEventId) {
        int shard = SessionJournalRecords.shardOf(streamEventId);
        if (shard < 0 || shard >= reported.length()) {
            return;
        }
        long record = SessionJournalRecords.recordOf(streamEventId);
        long current;
        while ((current = reported.get(shard)) < record && !reported.compareAndSet(shard, current, record)) {
            Thread.onSpinWait();
        }
    }

    /// The last record of a shard the active reported.
    ///
    /// @param shard the shard
    /// @return the record number, 0 before any
    public long reportedThrough(final int shard) {
        return reported.get(shard);
    }

    /// How many shards.
    ///
    /// @return the count
    public int shardCount() {
        return reported.length();
    }

    /// The spare takes over: from now every event is routed and reported. Those past what the
    /// active reported are marked as possibly reported before.
    public void takeOver() {
        for (int shard = 0; shard < takenOverAt.length; shard++) {
            takenOverAt[shard] = reported.get(shard);
        }
        following = false;
    }

    /// Asks the poller to say when it has routed every event through the given record of each
    /// shard; [#drained] then answers.
    ///
    /// @param targets the record of each shard, by shard index
    public void awaitDrained(final long[] targets) {
        drained = false;
        drainTargets = targets.clone();
    }

    /// Whether the poller has routed every event through the records [#awaitDrained] gave.
    ///
    /// @return whether drained
    public boolean drained() {
        return drained;
    }

    @Override
    public boolean admit(final MatchingEvent event) {
        if (!following) {
            return true;
        }
        long id = event.streamEventId();
        if (id == 0L) {
            return true;
        }
        int shard = SessionJournalRecords.shardOf(id);
        return shard < 0 || shard >= reported.length() || SessionJournalRecords.recordOf(id) <= reported.get(shard);
    }

    @Override
    public boolean following() {
        return following;
    }

    @Override
    public boolean uncertain(final MatchingEvent event) {
        long id = event.streamEventId();
        if (following || id == 0L) {
            return false;
        }
        int shard = SessionJournalRecords.shardOf(id);
        if (shard < 0 || shard >= takenOverAt.length) {
            return false;
        }
        long record = SessionJournalRecords.recordOf(id);
        // Between where the active's journal ended and the takeover's fence: the old process's.
        long[] targets = drainTargets;
        return record > takenOverAt[shard] && (targets == null || shard >= targets.length || record <= targets[shard]);
    }

    @Override
    public void onPolled() {
        long[] targets = drainTargets;
        if (targets == null || drained) {
            return;
        }
        for (int shard = 0; shard < targets.length && shard < shards.size(); shard++) {
            if (!shards.get(shard).drainedThrough(targets[shard])) {
                return;
            }
        }
        drained = true;
    }
}
