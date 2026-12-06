/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.cluster.ClusterCommandClient;

import io.aeron.security.AuthenticationException;

/// T-0588 (ADR 060, sections 1 to 3) — the deciding replica's thread of its own, `breach-decider`:
/// it campaigns for the lease ([DeciderLease]), connects producer 4094 to each shard under the
/// lease's token and opens its epochs, sends the commands that the applying thread queues
/// ([#offer]), and polls. The applying thread never waits for it: it reads what this thread
/// publishes ([#holding], [#fenceRecord]).
///
/// **It gives everything up** (its clients are closed, the queue cleared and the lease given up,
/// and it campaigns again) when a shard fences it, when the lease is lost, and on any error of its
/// clients (a connect that times out after a shard has had no leader for its limit), so that the
/// lease is never kept by a replica that has stopped deciding. **A shard of another protocol
/// version** (a `WRONG_VERSION` answer, or a connection the shard refuses as of another release)
/// stops it until the process is restarted, as does a fence in
/// `always` mode (whose lease is never taken again once given up). **It also gives the holding up when
/// the replica's applying thread stops stepping** ([#stepped], for [#STEP_STALL_NANOS]: the replica
/// stopped reading, or its step failed, [#abandon]), and does not campaign until steps resume: a
/// replica that cannot decide never keeps the lease.
///
/// Thread safety: [#offer], [#replicaReady], [#fenceEpochSeen] and the getters from any thread
/// (the applying thread); everything else on this thread.
final class DeciderWorker implements AutoCloseable {

    /// The producer id of the deciding role, shared by every replica (ADR 060, section 2).
    static final int PRODUCER_ID = 4094;
    /// How long the applying thread may go without a step before the holding is given up: well above the
    /// holds it makes while it still reads (a member's archive that does not answer, up to 2 s; a
    /// checkpoint's write), so that only a replica that has stopped loses the lease for it.
    static final long STEP_STALL_NANOS = TimeUnit.SECONDS.toNanos(10);

    private static final Logger LOG = LoggerFactory.getLogger(DeciderWorker.class);
    private static final int QUEUE = 4096;
    private static final long IDLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long CAMPAIGN_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    /// One shard's connection, as this thread uses it.
    interface Shard extends AutoCloseable {
        /// Polls the connection.
        void poll();

        /// The epoch the shard gave, 0 while none.
        ///
        /// @return the epoch
        int epoch();

        /// The number of this epoch's fence record in the shard's output, 0 while none.
        ///
        /// @return the record number
        long fenceRecord();

        /// Whether the shard fenced this producer.
        ///
        /// @return `true` if fenced
        boolean fenced();

        /// Whether the shard answered `WRONG_VERSION`.
        ///
        /// @return `true` if so
        boolean wrongVersion();

        /// Sends a command.
        ///
        /// @param command the command
        /// @return the request number; -1 if the outbox is full; [ClusterCommandClient#FENCED] if fenced
        long send(MatchingCommand command);

        /// A fence record of this producer read in the shard's output.
        ///
        /// @param epoch the record's epoch
        void fenceRecordSeen(int epoch);

        @Override
        void close();
    }

    /// Opens one shard's connection.
    @FunctionalInterface
    interface Connector {
        /// Connects to a shard and opens an epoch under the lease's token (it may wait for a leader).
        ///
        /// @param shard the shard
        /// @param token the lease's token
        /// @return the connection
        Shard open(int shard, long token);
    }

    /// A command queued for one shard, under one holding.
    private record Queued(long generation, int shard, MatchingCommand command) {
    }

    private final DeciderLease lease;
    private final Connector connector;
    private final int shards;
    private final long stallNanos;
    private final BlockingQueue<Queued> queue = new ArrayBlockingQueue<>(QUEUE);
    private final AtomicLongArray fenceRecords;
    private final AtomicIntegerArray fenceEpochs;
    private final AtomicLong fencedCount = new AtomicLong();
    private final Thread thread;
    private final List<Shard> open = new ArrayList<>();
    /// The current holding's number: this thread only.
    private long generation;
    /// The holding in force, published: the holding's number once every shard has given an epoch,
    /// else 0.
    private volatile long holding;
    private volatile boolean replicaReady;
    private volatile boolean wrongVersion;
    private volatile boolean stopped;
    /// The applying thread's last step, from `System.nanoTime()`; set by [#stepped].
    private volatile long lastStep;
    private volatile boolean stepSeen;
    private volatile boolean abandoned;
    private long lastCampaign = Long.MIN_VALUE / 2;

    /// Creates the worker and starts its thread.
    ///
    /// @param leaseArg the lease
    /// @param connectorArg opens each shard's connection
    /// @param shardsArg the number of shards
    DeciderWorker(final DeciderLease leaseArg, final Connector connectorArg, final int shardsArg) {
        this(leaseArg, connectorArg, shardsArg, STEP_STALL_NANOS);
    }

    /// Creates the worker with another stall limit (tests).
    ///
    /// @param leaseArg the lease
    /// @param connectorArg opens each shard's connection
    /// @param shardsArg the number of shards
    /// @param stallNanosArg how long the applying thread may go without a step
    DeciderWorker(final DeciderLease leaseArg, final Connector connectorArg, final int shardsArg,
            final long stallNanosArg) {
        this.stallNanos = stallNanosArg;
        this.lease = leaseArg;
        this.connector = connectorArg;
        this.shards = shardsArg;
        this.fenceRecords = new AtomicLongArray(shardsArg);
        this.fenceEpochs = new AtomicIntegerArray(shardsArg);
        this.thread = new Thread(this::run, "breach-decider");
        thread.setDaemon(true);
    }

    /// Starts the thread.
    void start() {
        thread.start();
    }

    // -------------------------------------------------------------------------
    // The applying thread's side
    // -------------------------------------------------------------------------

    /// The applying thread has stepped: called at the start of each step.
    ///
    /// @param nowNanos the step's time, from `System.nanoTime()`
    void stepped(final long nowNanos) {
        lastStep = nowNanos;
        stepSeen = true;
    }

    /// The step failed: the holding is given up at this thread's next turn.
    void abandon() {
        abandoned = true;
    }

    /// Whether the replica is ready; a replica that is not does not campaign.
    ///
    /// @param ready `true` if ready
    void replicaReady(final boolean ready) {
        this.replicaReady = ready;
    }

    /// A fence record of producer 4094 that the replica read in a shard's output.
    ///
    /// @param shard the shard
    /// @param epoch the record's epoch
    void fenceEpochSeen(final int shard, final int epoch) {
        fenceEpochs.accumulateAndGet(shard, epoch, Math::max);
    }

    /// The holding in force: a number that changes at every new holding, once every shard has given
    /// an epoch; 0 while this replica does not hold the lease with every epoch open.
    ///
    /// @return the holding's number, or 0
    long holding() {
        return holding;
    }

    /// The number of this holding's fence record in a shard.
    ///
    /// @param shard the shard
    /// @return the record number; 0 while none
    long fenceRecord(final int shard) {
        return fenceRecords.get(shard);
    }

    /// Queues a command for a shard, under a holding; it is sent only while that holding lasts.
    ///
    /// @param holdingArg the holding it was decided under
    /// @param shard the shard
    /// @param command the command, not used again by the caller
    /// @return `false` if the queue is full or the holding has ended
    boolean offer(final long holdingArg, final int shard, final MatchingCommand command) {
        return holdingArg == holding() && queue.offer(new Queued(holdingArg, shard, command));
    }

    /// How many times this replica was fenced, or gave up the lease for a fault, as its decider.
    ///
    /// @return the count
    long fencedCount() {
        return fencedCount.get();
    }

    /// Whether a shard answered `WRONG_VERSION`: this replica decides no more until restarted.
    ///
    /// @return `true` if so
    boolean wrongVersion() {
        return wrongVersion;
    }

    // -------------------------------------------------------------------------
    // The thread
    // -------------------------------------------------------------------------

    private void run() {
        while (!stopped) {
            int work;
            try {
                work = open.isEmpty() ? campaign() : serve();
            } catch (final RuntimeException e) {
                // An error of the clients is taken as a fence (ADR 060, section 3); a reconnect that a shard of
                // another release refuses ends it for good, as at the first connect (Codex's second branch pass).
                boolean refused = refusedFormat(e);
                LOG.error("Breach levels: the decider's connection to the shards failed{}; it gives up the lease",
                        refused ? " (a shard refused it as of another release: it decides no more until restarted)"
                                : "", e);
                giveUp(refused);
                work = 0;
            }
            if (work == 0) {
                LockSupport.parkNanos(IDLE_NANOS);
            }
        }
        giveUp(false);
    }

    private int campaign() {
        long now = System.nanoTime();
        if (!replicaReady || wrongVersion || !stepping(now) || now - lastCampaign < CAMPAIGN_NANOS) {
            return 0;
        }
        lastCampaign = now;
        abandoned = false; // a fault of an earlier holding's step is not this one's
        long token = lease.take();
        if (token == DeciderLease.NOT_TAKEN) {
            return 0;
        }
        for (int i = 0; i < shards; i++) {
            fenceRecords.set(i, 0L);
        }
        queue.clear();
        generation++;
        try {
            for (int shard = 0; shard < shards; shard++) {
                open.add(connector.open(shard, token));
            }
        } catch (final RuntimeException e) {
            if (refusedFormat(e)) {
                // A shard of another release refuses the connection itself (ClusterFormatAuthenticator), before
                // any WRONG_VERSION answer: the same fault, so the same end (Codex's branch review).
                LOG.error("Breach levels: a shard refused the decider's connection as of another release of the "
                        + "cluster protocol. This replica gives up the deciding lease and decides no more until "
                        + "restarted", e);
                giveUp(true);
                return 0;
            }
            LOG.error("Breach levels: the decider could not connect to every shard; it gives up the lease", e);
            giveUp(false);
            return 0;
        }
        LOG.warn("Breach levels: this replica opens its epochs in {} shards as the decider (token {}, holding {})",
                shards, token, generation);
        return 1;
    }

    private int serve() {
        long now = System.nanoTime();
        if (abandoned || !stepping(now)) {
            LOG.error("Breach levels: the replica's applying thread {}; this replica gives up the deciding lease",
                    abandoned ? "failed in the decider's step" : "has stopped stepping");
            abandoned = false;
            giveUp(false);
            return 1;
        }
        if (!lease.keep(System.nanoTime())) {
            giveUp(false); // before polling, whose clients may send their outboxes again
            return 1;
        }
        int polled = pollShards();
        if (polled < 0) {
            return 1; // the holding ended
        }
        boolean granted = polled == open.size();
        holding = granted ? generation : 0L;
        return granted ? drain() : 0;
    }

    /// Polls every shard's connection and takes up its grant.
    ///
    /// @return how many shards have given an epoch, or -1 if the holding ended (a fence, or a shard of
    ///         another protocol version)
    private int pollShards() {
        int granted = 0;
        for (int shard = 0; shard < open.size(); shard++) {
            Shard s = open.get(shard);
            s.poll();
            int seen = fenceEpochs.get(shard);
            if (seen != 0) {
                s.fenceRecordSeen(seen);
            }
            if (s.wrongVersion()) {
                LOG.error("Breach levels: shard {} answered WRONG_VERSION: it runs another release of the cluster "
                        + "protocol. This replica gives up the deciding lease and decides no more until restarted",
                        shard);
                giveUp(true);
                return -1;
            }
            if (s.fenced()) {
                LOG.warn("Breach levels: shard {} fenced this replica as the decider: another holds the lease",
                        shard);
                giveUp(false);
                return -1;
            }
            if (s.epoch() != 0) {
                if (fenceRecords.get(shard) == 0L) {
                    fenceRecords.set(shard, s.fenceRecord());
                }
                granted++;
            }
        }
        return granted;
    }

    /// Sends what the applying thread queued under this holding, in order, while the outboxes take it.
    private int drain() {
        int work = 0;
        Queued next;
        while ((next = queue.peek()) != null) {
            if (next.generation() != generation) {
                queue.poll();
                continue;
            }
            long sent = open.get(next.shard()).send(next.command());
            if (sent < 0L) {
                break; // fenced (seen at the next turn), or the outbox is full: the decider resends (R1)
            }
            queue.poll();
            work++;
        }
        return work;
    }

    /// Whether a connection's failure is a shard's refusal of its format (an Aeron authentication rejection).
    static boolean refusedFormat(final Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof AuthenticationException) {
                return true;
            }
        }
        return false;
    }

    /// Whether the applying thread has stepped within the stall limit ([#STEP_STALL_NANOS] by default).
    private boolean stepping(final long now) {
        return stepSeen && now - lastStep < stallNanos;
    }

    /// Ends the holding: closes the clients, clears the queue and gives up the lease.
    private void giveUp(final boolean forGood) {
        boolean held = !open.isEmpty();
        holding = 0L;
        queue.clear();
        for (final Shard shard : open) {
            try {
                shard.close();
            } catch (final RuntimeException e) {
                LOG.debug("Breach levels: closing a decider's shard connection", e);
            }
        }
        open.clear();
        if (forGood) {
            wrongVersion = true;
        }
        if (held) {
            fencedCount.incrementAndGet();
            if (!forGood && !lease.takenAgain()) {
                LOG.error("Breach levels: this replica (mode=always, no lease) stopped deciding, and decides no more "
                        + "until it is restarted; check that one replica only is set to always");
            }
        }
        lease.give();
        lastCampaign = System.nanoTime();
    }

    @Override
    public void close() {
        stopped = true;
        thread.interrupt();
        try {
            thread.join(TimeUnit.SECONDS.toMillis(5));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        lease.close();
    }

    // -------------------------------------------------------------------------
    // The cluster's connections
    // -------------------------------------------------------------------------

    /// Connects producer 4094 to each shard's cluster, as a gateway connects, with an answer stream of
    /// its own for each shard.
    ///
    /// @param aeronDirectory the replica's media driver
    /// @param ingressEndpoints each shard's ingress endpoints, by shard
    /// @param egressEndpoint where the clusters answer
    /// @param streamBase the first answer stream; shard `n` gets `streamBase + n`
    /// @return the connector
    static Connector cluster(final String aeronDirectory, final List<String> ingressEndpoints,
            final String egressEndpoint, final int streamBase) {
        return (shard, token) -> {
            ClusterCommandClient client = ClusterCommandClient.connect(aeronDirectory, ingressEndpoints.get(shard),
                    "aeron:udp?endpoint=" + egressEndpoint, streamBase + shard, PRODUCER_ID, 1024,
                    TimeUnit.SECONDS.toNanos(1), (request, outcome, command) -> { });
            client.stopAtRestore();
            client.leaseToken(token);
            client.openEpoch();
            return new ClientShard(client);
        };
    }

    /// A shard's connection over a [ClusterCommandClient].
    private record ClientShard(ClusterCommandClient client) implements Shard {
        @Override
        public void poll() {
            client.poll();
        }

        @Override
        public int epoch() {
            return client.epoch();
        }

        @Override
        public long fenceRecord() {
            return client.fenceRecord();
        }

        @Override
        public boolean fenced() {
            return client.fenced();
        }

        @Override
        public boolean wrongVersion() {
            return client.wrongVersion();
        }

        @Override
        public long send(final MatchingCommand command) {
            return client.send(command);
        }

        @Override
        public void fenceRecordSeen(final int epoch) {
            client.fenceRecordSeen(PRODUCER_ID, epoch);
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
