/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.cluster.ClusterCommandClient;

/// T-0539 (ADR 055, section 2) — knows each shard's leader, so that a replica reads a member that
/// is not it. For each shard it is a client of the cluster that sends nothing, as the market-data
/// processes are. Each client has a thread of its own, so that neither a long checkpoint write nor
/// another shard's missing leader times its session out.
///
/// A shard of one member has no client: its one member is read whatever it is.
///
/// Thread safety: [#leader] may be called from any thread.
public final class LeaderWatch implements AutoCloseable {

    /// A shard's leader is not known yet.
    public static final int UNKNOWN = -1;

    private static final Logger LOG = LoggerFactory.getLogger(LeaderWatch.class);
    private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int OUTBOX = 16;
    /// Each shard's cluster answers on a stream of its own: two clients on one channel and stream
    /// would take each other's answers.
    private static final int EGRESS_STREAM = 4240;

    /// A leader that the shard's client has not vouched for in this long is not known: the client's
    /// thread is then connecting again, and an election may have passed unseen.
    private static final long STALE_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final List<ShardSource> shards;
    private final String aeronDirectory;
    private final String egressChannel;
    private final AtomicIntegerArray leaders;
    private final AtomicLongArray vouchedAt;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean stopped;

    /// Creates the watch and starts a thread for each shard of several members. One thread for all
    /// would let a shard without a leader, whose connect waits for minutes, keep the other shards'
    /// clients from being polled: their sessions would time out and their elections go unseen.
    ///
    /// @param shardsArg the shards
    /// @param aeronDirectoryArg the replica's media driver
    /// @param egressEndpoint where the clusters answer: a host and a port, or port 0
    public LeaderWatch(final List<ShardSource> shardsArg, final String aeronDirectoryArg,
            final String egressEndpoint) {
        this.shards = shardsArg;
        this.aeronDirectory = aeronDirectoryArg;
        this.egressChannel = "aeron:udp?endpoint=" + egressEndpoint;
        this.leaders = new AtomicIntegerArray(shardsArg.size());
        this.vouchedAt = new AtomicLongArray(shardsArg.size());
        for (int shard = 0; shard < shardsArg.size(); shard++) {
            leaders.set(shard, UNKNOWN);
            if (shardsArg.get(shard).members() > 1) {
                int number = shard;
                Thread thread = new Thread(() -> run(number), "aggregation-leader-watch-" + shard);
                thread.setDaemon(true);
                threads.add(thread);
                thread.start();
            }
        }
    }

    /// A shard's leader.
    ///
    /// @param shard the shard
    /// @return the leader's member id, or [#UNKNOWN] if the shard's client has no session, or has
    ///         not been polled for two seconds
    public int leader(final int shard) {
        int leader = leaders.get(shard);
        return leader != UNKNOWN && System.nanoTime() - vouchedAt.get(shard) > STALE_NANOS ? UNKNOWN : leader;
    }

    private void run(final int shard) {
        ClusterCommandClient client = null;
        while (!stopped) {
            try {
                if (client == null) {
                    client = ClusterCommandClient.connect(aeronDirectory, shards.get(shard).ingressEndpoints(),
                            egressChannel, EGRESS_STREAM + shard, 0, 0, OUTBOX, RETRY_NANOS,
                            (request, outcome, command) -> { });
                }
                int work = client.poll();
                leaders.set(shard, client.leaderMemberId());
                vouchedAt.set(shard, System.nanoTime());
                if (work == 0) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                }
            } catch (final RuntimeException e) {
                leaders.set(shard, UNKNOWN);
                if (stopped) {
                    break; // the interrupt of close() ended a connect: Aeron's connect throws on it
                }
                // No leader in time, or the session was closed: the shard's leader is not known
                // until a new session is open.
                LOG.warn("Shard {}: the client that follows the leader failed, and connects again", shard, e);
                closeQuietly(shard, client);
                client = null;
                LockSupport.parkNanos(RETRY_NANOS);
            }
        }
        closeQuietly(shard, client);
    }

    private static void closeQuietly(final int shard, final @Nullable ClusterCommandClient client) {
        if (client != null) {
            try {
                client.close();
            } catch (final RuntimeException e) {
                LOG.debug("Shard {}: closing the client that follows the leader", shard, e);
            }
        }
    }

    /// Stops the threads and closes the clients.
    @Override
    public void close() {
        stopped = true;
        for (final Thread thread : threads) {
            thread.interrupt();
        }
        for (final Thread thread : threads) {
            try {
                thread.join(TimeUnit.SECONDS.toMillis(5));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
