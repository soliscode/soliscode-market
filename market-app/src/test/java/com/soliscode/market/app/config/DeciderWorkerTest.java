/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.security.AuthenticationException;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0588 (ADR 060, sections 1 to 3) — the deciding replica's own thread: it campaigns only while the
/// replica is ready, holds once every shard has given an epoch, sends only what was queued under the
/// holding in force, and gives the lease up when fenced, when it loses the lease and on an error; a
/// shard of another protocol version stops it for good.
@Tag("unit")
class DeciderWorkerTest {

    private static final Duration WAIT = Duration.ofSeconds(10);

    private final FakeLease lease = new FakeLease();
    private final List<FakeShard> shards = new CopyOnWriteArrayList<>();
    private final AtomicInteger connectFailures = new AtomicInteger();
    private volatile boolean stepping = true;
    private volatile boolean refuseFormat;
    private volatile boolean stepperStopped;
    private DeciderWorker worker;
    private Thread stepper;

    @AfterEach
    void tearDown() throws InterruptedException {
        stepperStopped = true;
        if (stepper != null) {
            stepper.join();
        }
        if (worker != null) {
            worker.close();
        }
    }

    @Test
    @DisplayName("it campaigns once the replica is ready, holds once every shard has given its epoch, and sends")
    void itHoldsOnceEveryShardHasGivenItsEpoch() {
        worker = started(2);
        pause();
        assertThat(lease.takes.get()).as("not while the replica is not ready").isZero();

        worker.replicaReady(true);
        await(() -> shards.size() == 2, "both shards connected");
        assertThat(shards).allSatisfy(s -> assertThat(s.token).isEqualTo(17L));
        assertThat(worker.holding()).as("no epoch yet").isZero();
        shards.get(0).grant(3, 100L);
        pause();
        assertThat(worker.holding()).as("one shard alone").isZero();
        shards.get(1).grant(4, 200L);
        await(() -> worker.holding() != 0L, "the holding");
        assertThat(worker.fenceRecord(0)).isEqualTo(100L);
        assertThat(worker.fenceRecord(1)).isEqualTo(200L);

        long holding = worker.holding();
        assertThat(worker.offer(holding, 1, command(9))).isTrue();
        await(() -> shards.get(1).sent.size() == 1, "the command sent");
        assertThat(shards.get(1).sent.get(0).firmId()).isEqualTo(9);
        assertThat(worker.offer(holding + 1, 0, command(9))).as("not the holding in force").isFalse();
        worker.fenceEpochSeen(0, 5);
        await(() -> shards.get(0).seen == 5, "a fence record handed on");
    }

    @Test
    @DisplayName("fenced, it gives the lease up and campaigns again with new connections")
    void fencedItGivesUpAndCampaignsAgain() {
        worker = held(1);
        long first = worker.holding();

        shards.get(0).fenced = true;
        await(() -> worker.holding() == 0L && lease.gives.get() == 1, "the holding ended");
        assertThat(worker.fencedCount()).isEqualTo(1L);
        assertThat(shards.get(0).closed).isTrue();

        await(() -> shards.size() == 2, "a new campaign");
        shards.get(1).grant(9, 300L);
        await(() -> worker.holding() != 0L, "the new holding");
        assertThat(worker.holding()).isNotEqualTo(first);
        assertThat(worker.offer(first, 0, command(1))).as("a state of the old holding is not sent").isFalse();
    }

    @Test
    @DisplayName("a lost lease, or an error of its connections, ends the holding; a wrong version ends it for good")
    void aLostLeaseAnErrorOrAWrongVersionEndTheHolding() {
        worker = held(1);
        lease.keep = false;
        await(() -> worker.holding() == 0L && lease.gives.get() == 1, "the lease lost");
        lease.keep = true;
        await(() -> shards.size() == 2, "a new campaign");
        shards.get(1).grant(1, 10L);
        await(() -> worker.holding() != 0L, "held again");

        shards.get(1).failing = true;
        await(() -> lease.gives.get() == 2, "an error given up as a fence");
        await(() -> shards.size() == 3, "a new campaign");
        shards.get(2).wrongVersion = true;
        await(() -> worker.wrongVersion() && lease.gives.get() == 3, "a wrong version");
        int connections = shards.size();
        pause();
        assertThat(shards).as("it campaigns no more").hasSize(connections);
    }

    @Test
    @DisplayName("a replica whose applying thread stops stepping, or whose step fails, gives the lease up and does "
            + "not campaign until steps resume")
    void aReplicaThatStopsSteppingGivesTheLeaseUp() {
        worker = held(1);
        stepping = false;
        await(() -> worker.holding() == 0L && lease.gives.get() == 1, "given up when the steps stalled");
        assertThat(worker.fencedCount()).isEqualTo(1L);
        int takes = lease.takes.get();
        pause();
        assertThat(lease.takes.get()).as("no campaign without steps").isEqualTo(takes);

        stepping = true;
        await(() -> shards.size() == 2, "a campaign once steps resume");
        shards.get(1).grant(2, 20L);
        await(() -> worker.holding() != 0L, "held again");
        worker.abandon();
        await(() -> worker.holding() == 0L && lease.gives.get() == 2, "given up when the step failed");
    }

    @Test
    @DisplayName("an always lease, once given up by a fence, is not taken again")
    void anAlwaysLeaseIsNotTakenAgain() {
        DeciderLease always = DeciderLease.always();
        assertThat(always.take()).isZero();
        assertThat(always.keep(0L)).isTrue();
        assertThat(always.takenAgain()).isFalse();
        always.give();
        assertThat(always.take()).isEqualTo(DeciderLease.NOT_TAKEN);
        assertThat(always.keep(0L)).isFalse();
        always.close();
        assertThat(lease.takenAgain()).as("a lease by default").isTrue();
    }

    @Test
    @DisplayName("a shard that refuses the connection as of another release stops it for good")
    void aFormatRefusalAtConnectStopsItForGood() {
        refuseFormat = true;
        worker = started(1);
        worker.replicaReady(true);
        await(() -> worker.wrongVersion() && lease.gives.get() == 1, "stopped for good");
        int takes = lease.takes.get();
        pause();
        assertThat(lease.takes.get()).as("no campaign after it").isEqualTo(takes);
        assertThat(DeciderWorker.refusedFormat(new IllegalStateException(new AuthenticationException("no"))))
                .isTrue();
        assertThat(DeciderWorker.refusedFormat(new IllegalStateException("no leader"))).isFalse();
    }

    @Test
    @DisplayName("a reconnect that a shard refuses as of another release stops it for good too")
    void aRefusedReconnectStopsItForGood() {
        worker = held(1);
        shards.get(0).refusing = true;
        await(() -> worker.wrongVersion() && lease.gives.get() == 1, "stopped for good");
        assertThat(worker.holding()).isZero();
    }

    @Test
    @DisplayName("a connection that cannot be made gives the lease up")
    void aConnectionThatCannotBeMadeGivesUp() {
        connectFailures.set(1);
        worker = started(1);
        worker.replicaReady(true);
        await(() -> lease.gives.get() >= 1, "the lease given up");
        await(() -> shards.size() == 1, "connected at the next campaign");
    }

    @Test
    @DisplayName("a full outbox leaves the command queued; a lease not taken is tried again")
    void aFullOutboxLeavesItQueued() {
        lease.refusals.set(2);
        worker = held(1);
        assertThat(lease.takes.get()).as("tried until taken").isEqualTo(3);
        FakeShard shard = shards.get(0);
        shard.full = true;
        assertThat(worker.offer(worker.holding(), 0, command(4))).isTrue();
        pause();
        assertThat(shard.sent).isEmpty();
        shard.full = false;
        await(() -> shard.sent.size() == 1, "sent once the outbox has room");
    }

    private DeciderWorker held(final int count) {
        DeciderWorker w = started(count);
        w.replicaReady(true);
        await(() -> shards.size() == count, "connected");
        for (int i = 0; i < count; i++) {
            shards.get(i).grant(1 + i, 10L + i);
        }
        await(() -> w.holding() != 0L, "held");
        return w;
    }

    private DeciderWorker started(final int count) {
        DeciderWorker w = new DeciderWorker(lease, (shard, token) -> {
            if (refuseFormat) {
                throw new AuthenticationException("the shard's format is another release's");
            }
            if (connectFailures.getAndDecrement() > 0) {
                throw new IllegalStateException("no leader");
            }
            FakeShard s = new FakeShard(token);
            shards.add(s);
            return s;
        }, count, Duration.ofMillis(500).toNanos());
        worker = w;
        w.start();
        stepper = new Thread(() -> {
            while (!stepperStopped) {
                if (stepping) {
                    w.stepped(System.nanoTime());
                }
                pauseShort();
            }
        }, "test-stepper");
        stepper.setDaemon(true);
        stepper.start();
        return w;
    }

    private static MatchingCommand command(final int firm) {
        return new MutableMatchingCommand().firmId(firm);
    }

    private static void pauseShort() {
        long until = System.nanoTime() + Duration.ofMillis(1).toNanos();
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    /// Lets the worker's thread run for a while (it parks 1 ms between idle turns).
    private static void pause() {
        long until = System.nanoTime() + Duration.ofMillis(50).toNanos();
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }

    private static void await(final BooleanSupplier condition, final String what) {
        long until = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.onSpinWait();
        }
    }

    /// A lease that is taken unless told to refuse, with token 17.
    private static final class FakeLease implements DeciderLease {
        private final AtomicInteger takes = new AtomicInteger();
        private final AtomicInteger gives = new AtomicInteger();
        private final AtomicInteger refusals = new AtomicInteger();
        private volatile boolean keep = true;

        @Override
        public long take() {
            takes.incrementAndGet();
            return refusals.getAndDecrement() > 0 ? NOT_TAKEN : 17L;
        }

        @Override
        public boolean keep(final long nowNanos) {
            return keep;
        }

        @Override
        public void give() {
            gives.incrementAndGet();
        }

        @Override
        public void close() {
            // nothing held
        }
    }

    /// A shard's connection, driven by the test.
    private static final class FakeShard implements DeciderWorker.Shard {
        private final long token;
        private final List<MatchingCommand> sent = new CopyOnWriteArrayList<>();
        private volatile int epoch;
        private volatile long fenceRecord;
        private volatile boolean fenced;
        private volatile boolean wrongVersion;
        private volatile boolean failing;
        private volatile boolean refusing;
        private volatile boolean full;
        private volatile boolean closed;
        private volatile int seen;

        FakeShard(final long tokenArg) {
            this.token = tokenArg;
        }

        void grant(final int epochArg, final long record) {
            fenceRecord = record;
            epoch = epochArg;
        }

        @Override
        public void poll() {
            if (failing) {
                throw new IllegalStateException("the connection failed");
            }
            if (refusing) {
                throw new IllegalStateException(new AuthenticationException("refused at a reconnect"));
            }
        }

        @Override
        public int epoch() {
            return epoch;
        }

        @Override
        public long fenceRecord() {
            return fenceRecord;
        }

        @Override
        public boolean fenced() {
            return fenced;
        }

        @Override
        public boolean wrongVersion() {
            return wrongVersion;
        }

        @Override
        public long send(final MatchingCommand command) {
            if (fenced) {
                return ClusterCommandClient.FENCED;
            }
            if (full) {
                return -1L;
            }
            sent.add(command);
            return sent.size();
        }

        @Override
        public void fenceRecordSeen(final int epochArg) {
            seen = epochArg;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
