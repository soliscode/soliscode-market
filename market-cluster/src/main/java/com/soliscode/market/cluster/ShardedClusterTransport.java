/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.Transport;
import com.soliscode.market.matching.MatchingInstruments;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

/// ADR 041 (T-0092) — the session side's transport to a venue of several shards, each its own
/// matching cluster ([ClusterSessionTransport]): a command goes to the shard its instrument is on,
/// a venue-wide one (a mass cancel, a kill switch, a transition of every instrument) to every
/// shard, and the events of every shard come back through one [#poll].
///
/// While an instrument moves between shards ([ShardMigrationAgent]) its commands are **held** from
/// the moment the source is fenced until the target trades it, then sent to the target in the
/// order they came. The hold and the fence are one step under the transport's lock, so no command
/// for the instrument reaches the source after its fence. The held commands are released only once
/// the consumer has taken every event the source wrote before its fence, so the session sees the
/// source's last events for an order before the target's first.
///
/// Thread safety: [#send] from any thread; [#poll] and [#drain] from one consumer thread.
public final class ShardedClusterTransport implements Transport<MatchingCommand, MatchingEvent> {

    private static final Logger LOG = LoggerFactory.getLogger(ShardedClusterTransport.class);
    private static final int ENCODE_CAPACITY = ClusterProtocol.MAX_MESSAGE_LENGTH;

    private final ClusterSessionTransport[] shards;
    private final Object lock = new Object();
    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer encodeBuffer = BufferUtil.allocateDirectAligned(ENCODE_CAPACITY, 64);
    private final ByteBuffer decodeBuffer = BufferUtil.allocateDirectAligned(ENCODE_CAPACITY, 64);
    /// Commands held while their instrument cuts over, by instrument; guarded by `lock`.
    private final Int2ObjectHashMap<ArrayDeque<byte[]>> held = new Int2ObjectHashMap<>();
    /// Releases waiting for the consumer to drain the source; guarded by `lock`.
    private final List<Release> releases = new ArrayList<>();
    private volatile boolean releasePending;
    /// The shard of each instrument by id; an instrument beyond it is on shard 0.
    private volatile int[] route;
    private int nextPoll;

    /// Creates the transport.
    ///
    /// @param shardsArg each shard's transport, by shard id
    /// @param routeArg the shard of each instrument, by instrument id
    public ShardedClusterTransport(final ClusterSessionTransport[] shardsArg, final int[] routeArg) {
        if (shardsArg.length == 0) {
            throw new IllegalArgumentException("no shards");
        }
        this.shards = shardsArg.clone();
        this.route = routeArg.clone();
        for (final int shard : routeArg) {
            if (shard < 0 || shard >= shardsArg.length) {
                throw new IllegalArgumentException("route names shard " + shard + " of " + shardsArg.length);
            }
        }
    }

    @Override
    public boolean send(final MatchingCommand command) {
        synchronized (lock) {
            if (MatchingInstruments.isVenueWide(command)) {
                boolean sent = true;
                for (final ClusterSessionTransport shard : shards) {
                    sent &= shard.send(command);
                }
                return sent;
            }
            int instrumentId = command.instrumentId();
            ArrayDeque<byte[]> queue = held.get(instrumentId);
            if (queue != null) {
                queue.add(encode(command));
                return true;
            }
            return shards[shardOf(instrumentId)].send(command);
        }
    }

    @Override
    public @Nullable MatchingEvent poll() {
        if (releasePending) {
            release();
        }
        int count = shards.length;
        for (int i = 0; i < count; i++) {
            int shard = (nextPoll + i) % count;
            MatchingEvent event = shards[shard].poll();
            if (event != null) {
                nextPoll = (shard + 1) % count;
                return event;
            }
        }
        return null;
    }

    @Override
    public int drain(final Consumer<MatchingEvent> handler, final int limit) {
        int count = 0;
        while (count < limit) {
            MatchingEvent event = poll();
            if (event == null) {
                break;
            }
            handler.accept(event);
            count++;
        }
        return count;
    }

    @Override
    public void close() {
        for (final ClusterSessionTransport shard : shards) {
            shard.close();
        }
    }

    /// The number of shards.
    ///
    /// @return the count
    public int shardCount() {
        return shards.length;
    }

    /// One shard's transport.
    ///
    /// @param shard the shard id
    /// @return its transport
    public ClusterSessionTransport shard(final int shard) {
        return shards[shard];
    }

    /// The shard an instrument is on.
    ///
    /// @param instrumentId the instrument
    /// @return its shard id
    public int shardOf(final int instrumentId) {
        int[] table = route;
        return instrumentId >= 0 && instrumentId < table.length ? table[instrumentId] : 0;
    }

    /// Holds the instrument's commands from now on and, in the same step, sends the source shard
    /// a migration request (the fence): every command for the instrument sent before it reaches the
    /// source before the fence, and none after.
    ///
    /// @param instrumentId the instrument
    /// @param kind the request ([ClusterProtocol#MIGRATE_FENCE])
    /// @param body its body
    /// @param offset where it starts
    /// @param length its length
    /// @return the request number at the source
    long holdAndSend(final int instrumentId, final int kind, final DirectBuffer body, final int offset,
            final int length) {
        synchronized (lock) {
            held.computeIfAbsent(instrumentId, id -> new ArrayDeque<>());
            return shards[shardOf(instrumentId)].sendMigration(kind, body, offset, length);
        }
    }

    /// Routes the instrument to `target` and sends it the held commands, once the consumer has taken
    /// every record of `source`'s stream up to `sourceRecord` (the fence's). Done by the consumer
    /// thread, at its next [#poll].
    ///
    /// @param instrumentId the instrument
    /// @param source the shard it leaves
    /// @param sourceRecord the source's fence record
    /// @param target the shard it trades on now
    void releaseWhenDrained(final int instrumentId, final int source, final long sourceRecord, final int target) {
        synchronized (lock) {
            releases.add(new Release(instrumentId, source, sourceRecord, target));
            releasePending = true;
        }
    }

    /// Stops holding an instrument without moving it (a cut-over abandoned): the held commands go to
    /// the shard it is still on.
    ///
    /// @param instrumentId the instrument
    void releaseInPlace(final int instrumentId) {
        synchronized (lock) {
            sendHeld(instrumentId, shardOf(instrumentId));
        }
    }

    private void release() {
        synchronized (lock) {
            for (int i = releases.size() - 1; i >= 0; i--) {
                Release r = releases.get(i);
                if (!shards[r.source].drainedThrough(r.sourceRecord)) {
                    continue;
                }
                releases.remove(i);
                int[] table = route;
                if (r.instrumentId >= table.length) {
                    table = Arrays.copyOf(table, r.instrumentId + 1);
                } else {
                    table = table.clone();
                }
                table[r.instrumentId] = r.target;
                route = table;
                int count = sendHeld(r.instrumentId, r.target);
                LOG.info("Instrument {} now routed to shard {}; {} held commands sent to it", r.instrumentId,
                        r.target, count);
            }
            releasePending = !releases.isEmpty();
        }
    }

    private int sendHeld(final int instrumentId, final int shard) {
        ArrayDeque<byte[]> queue = held.remove(instrumentId);
        if (queue == null) {
            return 0;
        }
        int count = queue.size();
        for (final byte[] bytes : queue) {
            decodeBuffer.clear();
            decodeBuffer.put(bytes);
            shards[shard].send(codec.decodeCommand(decodeBuffer, 0));
        }
        return count;
    }

    private byte[] encode(final MatchingCommand command) {
        int length = codec.encode(command, encodeBuffer, 0);
        byte[] bytes = new byte[length];
        encodeBuffer.get(0, bytes);
        return bytes;
    }

    /// A release waiting for the consumer to drain the source.
    private record Release(int instrumentId, int source, long sourceRecord, int target) {
    }
}
