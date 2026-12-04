/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0511 — the operator's fork command line against a stand-in for the shard: what it sends, in
/// which order, and what it reports when the shard does not answer, refuses, or was already forked.
/// `MatchingClusterIncarnationTest` runs it against a cluster.
@Tag("unit")
class ForkShardLogMainTest {

    private static final long SHORT = 20_000_000L;
    private static final long PARENT = 0x1111L;

    @Test
    @DisplayName("a first run sends the fork alone, with the boundary it read, and reports the new incarnation")
    void aFirstRunSendsTheFork() {
        FakeShard shard = new FakeShard(PARENT, 4_096L);

        long forked = ForkShardLogMain.fork(shard, 0L, SHORT);

        assertThat(forked).isNotZero().isNotEqualTo(PARENT);
        assertThat(shard.sent).as("T-0543: the fork alone: no fence, and no request for an epoch")
                .containsExactly("fork " + Long.toHexString(forked) + " 4096");
        assertThat(shard.incarnation).isEqualTo(forked);
    }

    @Test
    @DisplayName("run again with its number, it only reports a fork that was applied, and sends the same number if not")
    void runAgainWithItsNumber() {
        FakeShard applied = new FakeShard(0x7777L, 9_000L);
        assertThat(ForkShardLogMain.fork(applied, 0x7777L, SHORT)).isEqualTo(0x7777L);
        assertThat(applied.sent).as("already in that incarnation: nothing sent").isEmpty();

        FakeShard cutOff = new FakeShard(PARENT, 4_096L);
        assertThat(ForkShardLogMain.fork(cutOff, 0x7777L, SHORT)).isEqualTo(0x7777L);
        assertThat(cutOff.sent).containsExactly("fork 7777 4096");
    }

    @Test
    @DisplayName("it sends nothing if the shard does not answer with its incarnation")
    void itSendsNothingIfTheShardDoesNotAnswer() {
        FakeShard silent = new FakeShard(0L, 0L);

        assertThat(ForkShardLogMain.fork(silent, 0L, SHORT)).isZero();
        assertThat(silent.sent).isEmpty();
    }

    @Test
    @DisplayName("a refused fork, and one that is not answered, are reported as not forked")
    void aRefusedOrUnansweredForkIsNotForked() {
        FakeShard refusing = new FakeShard(PARENT, 4_096L);
        refusing.forkOutcome = ClusterProtocol.REFUSED;
        assertThat(ForkShardLogMain.fork(refusing, 0L, SHORT)).isZero();
        assertThat(refusing.incarnation).isEqualTo(PARENT);

        FakeShard exhausted = new FakeShard(PARENT, 4_096L);
        exhausted.forkOutcome = ClusterProtocol.NO_INCARNATION; // any outcome but applied or duplicate
        assertThat(ForkShardLogMain.fork(exhausted, 0L, SHORT)).isZero();
        assertThat(exhausted.incarnation).isEqualTo(PARENT);

        FakeShard deaf = new FakeShard(PARENT, 4_096L);
        deaf.forkOutcome = -1;
        assertThat(ForkShardLogMain.fork(deaf, 0L, SHORT)).isZero();
    }

    @Test
    @DisplayName("T-0543: a fork that the cluster does not take is offered again until it does, and is sent once")
    void aForkThatIsNotTakenIsOfferedAgain() {
        FakeShard busy = new FakeShard(PARENT, 4_096L);
        busy.pushBacks = 3;

        long forked = ForkShardLogMain.fork(busy, 0L, SHORT);

        assertThat(forked).isNotZero();
        assertThat(busy.offers).as("three pushed back, then taken").isEqualTo(4);
        assertThat(busy.sent).as("the same fork each time: one reached the shard")
                .containsExactly("fork " + Long.toHexString(forked) + " 4096");

        FakeShard closed = new FakeShard(PARENT, 4_096L);
        closed.pushBacks = Integer.MAX_VALUE;
        assertThat(ForkShardLogMain.fork(closed, 0L, SHORT)).as("never taken: not forked").isZero();
        assertThat(closed.sent).isEmpty();
    }

    @Test
    @DisplayName("a fork acknowledged as a duplicate was applied by an earlier run")
    void aDuplicateForkWasApplied() {
        FakeShard shard = new FakeShard(PARENT, 4_096L);
        shard.forkOutcome = ClusterProtocol.DUPLICATE;
        shard.applyOnDuplicate = true;

        assertThat(ForkShardLogMain.fork(shard, 0x7777L, SHORT)).isEqualTo(0x7777L);
    }

    @Test
    @DisplayName("a shard that reports another incarnation after the fork is reported as not forked")
    void aShardThatReportsAnotherIncarnationIsNotForked() {
        FakeShard shard = new FakeShard(PARENT, 4_096L);
        shard.keepsParent = true;

        assertThat(ForkShardLogMain.fork(shard, 0L, SHORT)).isZero();
    }

    @Test
    @DisplayName("too few arguments are refused with status 2, before anything is started")
    void tooFewArgumentsAreRefused() {
        assertThat(ForkShardLogMain.run(new String[] {"0=localhost:9000", "aeron:udp?endpoint=localhost:0"}))
                .isEqualTo(2);
    }

    /// A shard that answers at once.
    private static final class FakeShard implements ForkShardLogMain.Shard {
        private final List<String> sent = new ArrayList<>();
        private final long boundary;
        private long incarnation;
        private long pendingFork;
        /// How many offers of the fork the cluster pushes back before it takes one.
        private int pushBacks;
        private int offers;
        private int forkOutcome = ClusterProtocol.APPLIED;
        private boolean applyOnDuplicate;
        private boolean keepsParent;
        private ClusterCommandClient.AckListener listener = (request, outcome, command) -> { };

        FakeShard(final long incarnationArg, final long boundaryArg) {
            this.incarnation = incarnationArg;
            this.boundary = boundaryArg;
        }

        @Override
        public long incarnation() {
            return incarnation;
        }

        @Override
        public long restoreBoundary() {
            return boundary;
        }

        @Override
        public void askIncarnation() {
            // The answer is already there.
        }

        @Override
        public long sendFork(final long newIncarnation, final long boundaryArg) {
            if (offers++ < pushBacks) {
                return -1L;
            }
            sent.add("fork " + Long.toHexString(newIncarnation) + " " + boundaryArg);
            pendingFork = newIncarnation;
            return 0L; // T-0543: a fork is not numbered: its outcome is acknowledged as request 0
        }

        @Override
        public void onAck(final ClusterCommandClient.AckListener listenerArg) {
            this.listener = listenerArg;
        }

        @Override
        public int poll() {
            if (pendingFork == 0L || forkOutcome < 0) {
                return 0;
            }
            boolean applies = forkOutcome == ClusterProtocol.APPLIED
                    || (forkOutcome == ClusterProtocol.DUPLICATE && applyOnDuplicate);
            if (applies && !keepsParent) {
                incarnation = pendingFork;
            }
            pendingFork = 0L;
            listener.onAck(1L, ClusterProtocol.REFUSED, 0L); // another request's: not the fork's
            listener.onAck(0L, forkOutcome, 0L);
            return 1;
        }
    }
}
