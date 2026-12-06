/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.BlockStates;
import com.soliscode.market.aggregation.OrderRecords;
import com.soliscode.market.aggregation.Totals;
import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.session.BreachDecider;
import com.soliscode.market.session.BreachLevel;
import com.soliscode.market.session.BreachLevelList;
import com.soliscode.market.session.BreachLevelLists;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0588 (ADR 060, sections 2 to 4) — the deciding replica's step: no decider until the holding has
/// every epoch and the replica is past its fence records; then the firms' totals summed over every
/// producer, the shards' states from the replica's tables, a pending release of shard 0 applied and
/// named, and the decider dropped when the holding ends.
@Tag("unit")
class ReplicaDeciderTest {

    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final int FIRM = 7;
    private static final BreachLimit EXPOSURE = BreachLimit.FIRM_OPEN_EXPOSURE;
    private static final long FENCE_0 = 40L;
    private static final long FENCE_1 = 60L;

    private final List<Shard> shards = new CopyOnWriteArrayList<>();
    private final OrderRecords state = new OrderRecords(2, 1_000L, 100L);
    private DeciderWorker worker;
    private ReplicaDecider step;
    private volatile boolean failing;

    @BeforeEach
    void setUp() {
        worker = new DeciderWorker(DeciderLease.always(), (shard, token) -> {
            Shard s = new Shard();
            shards.add(s);
            return s;
        }, 2);
        BreachLevelList list = new BreachLevelList(List.of(
                new BreachLevel(80, BreachAction.ALERT, 0L, BreachLevel.Release.AUTO, 75),
                new BreachLevel(100, BreachAction.REJECT_NEW, 0L, BreachLevel.Release.OPERATOR, 0)));
        step = new ReplicaDecider(worker, new BreachLevelLists(Map.of(EXPOSURE, list), Map.of()),
                new ReplicaDecider.Limits() {
                    @Override
                    public long limit(final int firm, final BreachLimit limit) {
                        if (failing) {
                            throw new IllegalStateException("no limits");
                        }
                        return limit == EXPOSURE ? 1_000L : 0L;
                    }

                    @Override
                    public int[] firms() {
                        return new int[] {FIRM};
                    }
                }, 2, BreachDecider.DEFAULT_RESEND_NANOS);
        worker.start();
    }

    @AfterEach
    void tearDown() {
        worker.close();
    }

    @Test
    @DisplayName("it decides once past its fence records, from every producer's totals, and names a pending release")
    void itDecidesOncePastItsFenceRecords() {
        step.step(state, System.nanoTime(), true);
        await(() -> shards.size() == 2, "the connections");
        shards.get(0).fenceRecord = FENCE_0;
        shards.get(1).fenceRecord = FENCE_1;
        shards.get(0).epoch = 1;
        shards.get(1).epoch = 1;
        await(() -> worker.holding() != 0L, "the holding");
        place(0, FENCE_0 - 1);
        place(1, FENCE_1);
        step.step(state, System.nanoTime(), true);
        assertThat(step.decider()).as("shard 0 is not past its fence record yet").isNull();

        place(0, FENCE_0);
        state.totals().open(new Totals.Counted(FIRM, 1, 600L, 0L));
        state.totals().open(new Totals.Counted(FIRM, 2, 550L, 0L)); // 1,150 of 1,000, over two producers
        step.step(state, System.nanoTime(), true);
        assertThat(step.decider()).isNotNull();
        assertThat(step.takeUps()).isEqualTo(1L);
        await(() -> !shards.get(0).sent.isEmpty() && !shards.get(1).sent.isEmpty(), "the state sent");
        MatchingCommand level = shards.get(0).sent.get(0);
        assertThat(level.commandType()).isEqualTo(CommandType.BREACH_LEVEL.wireValue());
        assertThat(level.firmId()).isEqualTo(FIRM);
        assertThat(level.quantity()).as("both levels: the total is summed over the producers").isEqualTo(0b11L);
        assertThat(level.orderType()).isEqualTo(BreachAction.REJECT_NEW.wireValue());
        assertThat(level.orderId()).as("no release applied yet").isZero();

        state.totals().close(new Totals.Counted(FIRM, 1, 600L, 0L)); // 550: the operator level stays
        state.blockStates().release(0, FIRM, EXPOSURE, 51L);
        step.step(state, System.nanoTime() + BreachDecider.EVALUATE_NANOS, true);
        assertThat(step.decider().releaseApplied(FIRM, EXPOSURE)).isEqualTo(51L);
        await(() -> shards.get(0).sent.stream().anyMatch(c -> c.orderId() == 51L), "the release's answer");
        MatchingCommand answer = shards.get(0).sent.stream().filter(c -> c.orderId() == 51L).findFirst()
                .orElseThrow();
        assertThat(answer.orderType()).as("released, and the total below the alert's release").isEqualTo(
                BreachAction.NONE.wireValue());
        // Shard 0 records the answer, naming the release: the release is no longer pending, and the decider's
        // answer is done.
        state.blockStates().breach(new BlockStates.BreachKey(0, FIRM, EXPOSURE), 0L, BreachAction.NONE, 0L, 0L, 0L,
                FENCE_0 + 20, 51L);
        state.blockStates().breach(new BlockStates.BreachKey(1, FIRM, EXPOSURE), 0L, BreachAction.NONE, 0L, 0L, 0L,
                FENCE_1 + 20, 51L);
        assertThat(state.blockStates().pendingReleases()).isEmpty();
        await(() -> {
            step.step(state, System.nanoTime(), true);
            return !step.decider().pending(FIRM, EXPOSURE);
        }, "the answer recorded");

        shards.get(1).fenced = true;
        await(() -> worker.holding() == 0L, "the holding ended");
        step.step(state, System.nanoTime(), true);
        assertThat(step.decider()).as("dropped with the holding").isNull();
    }

    @Test
    @DisplayName("a step that fails drops the decider and gives the holding up, keeping the counts")
    void aStepThatFailsGivesTheHoldingUp() {
        step.step(state, System.nanoTime(), true);
        await(() -> shards.size() == 2, "the connections");
        shards.get(0).fenceRecord = FENCE_0;
        shards.get(1).fenceRecord = FENCE_1;
        shards.get(0).epoch = 1;
        shards.get(1).epoch = 1;
        await(() -> worker.holding() != 0L, "the holding");
        place(0, FENCE_0);
        place(1, FENCE_1);
        state.totals().open(new Totals.Counted(FIRM, 1, 1_150L, 0L));
        step.step(state, System.nanoTime(), true);
        assertThat(step.decider()).isNotNull();
        assertThat(step.setCount(BreachAction.REJECT_NEW)).isEqualTo(1L);

        failing = true;
        await(() -> {
            step.step(state, System.nanoTime(), true); // the decider evaluates every 10 ms, by its own clock
            return step.decider() == null;
        }, "the decider dropped when its step failed");
        failing = false;
        step.step(state, System.nanoTime(), true);
        assertThat(step.decider()).as("none made again under the failed holding, or after it ended").isNull();
        assertThat(step.setCount(BreachAction.REJECT_NEW)).as("its counts kept").isEqualTo(1L);
        assertThat(step.releasedCount(BreachAction.REJECT_NEW)).isZero();
        await(() -> worker.holding() == 0L, "the holding given up");
    }

    @Test
    @DisplayName("a replica that is not ready does not campaign, and reads the fence records it holds")
    void aReplicaThatIsNotReadyDoesNotCampaign() {
        BlockStates.BreachKey key = new BlockStates.BreachKey(0, FIRM, EXPOSURE);
        state.blockStates().breach(key, 0b1L, BreachAction.ALERT, 0L, 0L, 1L, 3L, 0L);
        step.step(state, System.nanoTime(), false);
        long until = System.nanoTime() + Duration.ofMillis(50).toNanos();
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertThat(shards).isEmpty();
        assertThat(step.decider()).isNull();
    }

    private void place(final int shard, final long record) {
        state.applied(shard, new Place(1L, 1L, shard, record, 0, record, record * 100L));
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

    /// A shard's connection that gives its epoch when the test says.
    private static final class Shard implements DeciderWorker.Shard {
        private final List<MatchingCommand> sent = new CopyOnWriteArrayList<>();
        private volatile int epoch;
        private volatile long fenceRecord;
        private volatile boolean fenced;

        @Override
        public void poll() {
            // nothing to read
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
            return false;
        }

        @Override
        public long send(final MatchingCommand command) {
            sent.add(command);
            return sent.size();
        }

        @Override
        public void fenceRecordSeen(final int epochArg) {
            // nothing to judge
        }

        @Override
        public void close() {
            // nothing held
        }
    }
}
