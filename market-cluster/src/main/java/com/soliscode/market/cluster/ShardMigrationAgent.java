/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// ADR 041 (T-0092) — the session process's migration agent: moves an instrument from the shard it
/// is on to another, while it trades ("Migration": pre-copy, then catch up on commands).
///
/// [#begin] asks the source for a copy; the agent forwards the copy's chunks and then every tapped
/// command of the source's output stream into the target's log, as they arrive. [#progress] gives
/// how far the target has applied them. [#cutOver] holds the instrument's commands and fences the
/// source in one step ([ShardedClusterTransport#holdAndSend]); at the fence record the agent asks the
/// target to take the instrument from the last tapped command, and once it does, the held commands
/// go to the target. [#cancel] abandons a move before its fence.
///
/// The coordinator drives the phases (`InstrumentMigrator`, through etcd in `market-app`); the
/// agent only moves the data.
///
/// Thread safety: the records arrive on the transport's consumer thread, the calls on any thread;
/// the moves are guarded by the agent's lock. Acknowledgements arrive on whichever thread polls a
/// shard's client, possibly while it holds that shard's lock, so they only record a number.
public final class ShardMigrationAgent {

    /// Where a move stands.
    public enum State {
        /// The source has been asked for a copy.
        COPYING,
        /// The target holds the copy and applies the source's commands.
        CATCHING_UP,
        /// The source is fenced; the target is asked to take the instrument.
        CUTTING_OVER,
        /// The target trades the instrument.
        ACTIVE,
        /// A shard refused a step; see the members' logs.
        FAILED,
        /// Abandoned before the fence.
        CANCELLED
    }

    /// How far a move has gone.
    ///
    /// @param instrumentId the instrument
    /// @param sourceShard the shard it leaves
    /// @param targetShard the shard it goes to
    /// @param state where it stands
    /// @param copiedAt the source's command number of the copy, -1 before it
    /// @param head the last source command forwarded (the copy's, then each tap)
    /// @param applied the last source command the target has applied
    /// @param fencedAt the last command the source tapped before its fence, -1 before it
    /// @param error why it failed, if it did
    public record Progress(int instrumentId, int sourceShard, int targetShard, State state, long copiedAt,
            long head, long applied, long fencedAt, @Nullable String error) {

        /// The source commands forwarded and not yet applied by the target.
        ///
        /// @return the lag
        public long lag() {
            return Math.max(0L, head - applied);
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(ShardMigrationAgent.class);

    private final ShardedClusterTransport venue;
    private final Map<Integer, Move> moves = new ConcurrentHashMap<>();
    /// The highest request each shard has acknowledged.
    private final AtomicLongArray acked;
    private final UnsafeBuffer scratch = new UnsafeBuffer(new byte[ClusterProtocol.MAX_MESSAGE_LENGTH]);
    private final Object lock = new Object();

    /// Creates the agent over a venue's shards and listens to their streams.
    ///
    /// @param venueArg the session's transport to the shards
    public ShardMigrationAgent(final ShardedClusterTransport venueArg) {
        this.venue = venueArg;
        this.acked = new AtomicLongArray(venueArg.shardCount());
        for (int i = 0; i < venueArg.shardCount(); i++) {
            int shard = i;
            ClusterSessionTransport transport = venueArg.shard(i);
            transport.onMigration((number, subtype, instrumentId, buffer, offset, length) ->
                    onRecord(shard, number, subtype, instrumentId, buffer, offset, length));
            transport.onAck((request, outcome, command) -> acked.accumulateAndGet(shard, request, Math::max));
        }
    }

    /// Starts moving an instrument to another shard: asks its shard for a copy.
    ///
    /// @param instrumentId the instrument
    /// @param targetShard the shard it goes to
    /// @return the move's progress
    /// @throws IllegalArgumentException if it is already on that shard, or the shard does not exist
    /// @throws IllegalStateException if it is already moving
    public Progress begin(final int instrumentId, final int targetShard) {
        synchronized (lock) {
            int source = venue.shardOf(instrumentId);
            if (targetShard < 0 || targetShard >= venue.shardCount() || targetShard == source) {
                throw new IllegalArgumentException("instrument " + instrumentId + " is on shard " + source
                        + "; cannot move it to shard " + targetShard + " of " + venue.shardCount());
            }
            Move existing = moves.get(instrumentId);
            if (existing != null && !existing.finished()) {
                throw new IllegalStateException("instrument " + instrumentId + " is already moving");
            }
            Move move = new Move(instrumentId, source, targetShard);
            moves.put(instrumentId, move);
            scratch.putInt(0, instrumentId);
            venue.shard(source).sendMigration(ClusterProtocol.MIGRATE_BEGIN, scratch, 0, 4);
            LOG.info("Migration of instrument {}: from shard {} to shard {}: copy asked", instrumentId, source,
                    targetShard);
            return move.progress(acked.get(targetShard));
        }
    }

    /// How far a move has gone.
    ///
    /// @param instrumentId the instrument
    /// @return its progress, if it has been started
    public Optional<Progress> progress(final int instrumentId) {
        synchronized (lock) {
            Move move = moves.get(instrumentId);
            return move == null ? Optional.empty() : Optional.of(move.progress(acked.get(move.target)));
        }
    }

    /// Cuts the instrument over: holds its commands and fences the source, in one step; the rest
    /// follows the shards' records.
    ///
    /// @param instrumentId the instrument
    /// @throws IllegalStateException if the move is not catching up
    public void cutOver(final int instrumentId) {
        synchronized (lock) {
            Move move = moves.get(instrumentId);
            if (move == null || move.state != State.CATCHING_UP) {
                throw new IllegalStateException("instrument " + instrumentId + " is not catching up: "
                        + (move == null ? "no move" : move.state));
            }
            move.state = State.CUTTING_OVER;
            scratch.putInt(0, instrumentId);
            venue.holdAndSend(instrumentId, ClusterProtocol.MIGRATE_FENCE, scratch, 0, 4);
            LOG.info("Migration of instrument {}: commands held; source shard {} fenced", instrumentId, move.source);
        }
    }

    /// Abandons a move before its fence: the source stops tapping and the target drops its copy.
    ///
    /// @param instrumentId the instrument
    /// @return whether there was a move to abandon
    public boolean cancel(final int instrumentId) {
        synchronized (lock) {
            Move move = moves.get(instrumentId);
            if (move == null || move.finished() || move.state == State.CUTTING_OVER) {
                return false;
            }
            move.state = State.CANCELLED;
            scratch.putInt(0, instrumentId);
            venue.shard(move.source).sendMigration(ClusterProtocol.MIGRATE_CANCEL, scratch, 0, 4);
            venue.shard(move.target).sendMigration(ClusterProtocol.MIGRATE_CANCEL, scratch, 0, 4);
            LOG.info("Migration of instrument {}: cancelled", instrumentId);
            return true;
        }
    }

    private void onRecord(final int shard, final long number, final int subtype, final int instrumentId,
            final DirectBuffer buffer, final int offset, final int length) {
        synchronized (lock) {
            Move move = moves.get(instrumentId);
            if (move == null || move.finished()) {
                return;
            }
            if (shard == move.source) {
                fromSource(move, number, subtype, buffer, offset, length);
            } else if (shard == move.target) {
                fromTarget(move, subtype);
            }
        }
    }

    private void fromSource(final Move move, final long number, final int subtype, final DirectBuffer buffer,
            final int offset, final int length) {
        switch (subtype) {
            case ClusterProtocol.MIG_COPY -> {
                move.copiedAt = buffer.getLong(offset);
                move.head = Math.max(move.head, move.copiedAt);
                forward(move, ClusterProtocol.MIGRATE_LOAD, buffer, offset, length, -1L);
            }
            case ClusterProtocol.MIG_TAP -> {
                long sourceCommand = buffer.getLong(offset);
                move.head = sourceCommand;
                forward(move, ClusterProtocol.MIGRATE_APPLY, buffer, offset, length, sourceCommand);
            }
            case ClusterProtocol.MIG_FENCED -> {
                move.fencedAt = buffer.getLong(offset);
                move.fenceRecord = number;
                scratch.putInt(0, move.instrumentId);
                scratch.putLong(4, move.fencedAt);
                venue.shard(move.target).sendMigration(ClusterProtocol.MIGRATE_ACTIVATE, scratch, 0, 12);
                LOG.info("Migration of instrument {}: source fenced after its command {}; target asked to take it",
                        move.instrumentId, move.fencedAt);
            }
            case ClusterProtocol.MIG_REFUSED -> move.fail("the source shard refused a step");
            default -> {
                // Records of the other subtypes come from a target.
            }
        }
    }

    private void fromTarget(final Move move, final int subtype) {
        switch (subtype) {
            case ClusterProtocol.MIG_LOADED -> {
                move.loaded = true;
                if (move.state == State.COPYING) {
                    move.state = State.CATCHING_UP;
                }
                LOG.info("Migration of instrument {}: the target holds the copy of command {}", move.instrumentId,
                        move.copiedAt);
            }
            case ClusterProtocol.MIG_ACTIVATED -> {
                move.state = State.ACTIVE;
                move.appliedThrough = move.fencedAt;
                venue.releaseWhenDrained(move.instrumentId, move.source, move.fenceRecord, move.target);
                LOG.info("Migration of instrument {}: trades on shard {}", move.instrumentId, move.target);
            }
            case ClusterProtocol.MIG_REFUSED -> move.fail("the target shard refused a step");
            default -> {
                // Records of the other subtypes come from a source.
            }
        }
    }

    /// Sends a source record's fields to the target as a request: the instrument, then the fields.
    private void forward(final Move move, final int kind, final DirectBuffer buffer, final int offset,
            final int length, final long sourceCommand) {
        scratch.putInt(0, move.instrumentId);
        scratch.putBytes(4, buffer, offset, length);
        long request = venue.shard(move.target).sendMigration(kind, scratch, 0, 4 + length);
        if (sourceCommand >= 0) {
            move.pending.add(new long[] {request, sourceCommand});
        }
    }

    /// One instrument's move.
    private static final class Move {
        private final int instrumentId;
        private final int source;
        private final int target;
        /// Forwarded taps not yet known to be applied: {target request, source command}.
        private final ArrayDeque<long[]> pending = new ArrayDeque<>();
        private State state = State.COPYING;
        private boolean loaded;
        private long copiedAt = -1L;
        private long head = -1L;
        private long appliedThrough = -1L;
        private long fencedAt = -1L;
        private long fenceRecord = -1L;
        private @Nullable String error;

        Move(final int instrumentIdArg, final int sourceArg, final int targetArg) {
            this.instrumentId = instrumentIdArg;
            this.source = sourceArg;
            this.target = targetArg;
        }

        boolean finished() {
            return state == State.ACTIVE || state == State.FAILED || state == State.CANCELLED;
        }

        void fail(final String why) {
            state = State.FAILED;
            error = why;
            LOG.error("Migration of instrument {} from shard {} to shard {} failed: {}", instrumentId, source, target,
                    why);
        }

        /// Its progress, given the highest request the target has acknowledged (each request is
        /// applied in order, so its acknowledgement covers every earlier one).
        Progress progress(final long targetAcked) {
            while (!pending.isEmpty() && pending.peekFirst()[0] <= targetAcked) {
                appliedThrough = pending.pollFirst()[1];
            }
            long applied = loaded ? Math.max(appliedThrough, copiedAt) : -1L;
            return new Progress(instrumentId, source, target, state, copiedAt, head, applied, fencedAt, error);
        }
    }
}
