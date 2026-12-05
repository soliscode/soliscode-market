/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.ReadBackProtocol.Answer;
import com.soliscode.market.aggregation.ReadBackProtocol.Heading;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackProtocol.Status;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0513 (ADR 056, section 4) — the steps of a gateway's read-back, against shards and replicas
/// that the test plays: a replica is chosen before anything is fenced, the state is asked as of the
/// fence records' identities, it is taken only once it covers what each shard keeps, and a shard
/// whose kept output is lost makes the steps start again from the state.
@Tag("unit")
class GatewayReadBackTest {

    private static final long INCARNATION = 0xA1L;
    private static final Duration PAUSE = Duration.ofMillis(1);

    private static final long TEN_SECONDS = TimeUnit.SECONDS.toNanos(10);

    private final List<String> steps = new ArrayList<>();
    private final List<String> connects = new ArrayList<>();
    /// How long each request for a tail was allowed.
    private final List<Long> tailTimeouts = new ArrayList<>();
    private final Map<String, FakeReplica> replicas = new HashMap<>();
    private final AtomicBoolean stopping = new AtomicBoolean();

    @Test
    @DisplayName("a replica is chosen first, then each shard is fenced and held, the state is built, and the "
            + "shards are released at the state's places")
    void theStepsInOrder() {
        FakeShard one = new FakeShard("s0", 100L);
        FakeShard two = new FakeShard("s1", 40L);
        replica("r1").headings.add(heading(true, false, 0L, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(120L, 55L)));
        FakeInstaller installer = new FakeInstaller();

        GatewayReadBack.Result result = readBack(List.of(one, two), List.of("r1"), installer, false).run();

        assertThat(steps).containsExactly("r1.heading", "s0.openEpoch", "s0.holdFrom(100)", "s1.openEpoch",
                "s1.holdFrom(40)", "r1.state(7, [100, 40])", "reset", "install", "s0.release(120)",
                "s1.release(55)", "done");
        assertThat(result.replica()).isEqualTo("r1");
        assertThat(result.fences()).containsExactly(new RecordId(INCARNATION, 100L), new RecordId(INCARNATION, 40L));
        assertThat(result.places()).extracting(RecordId::recordNumber).containsExactly(120L, 55L);
        assertThat(result.attempts()).isEqualTo(1);
        assertThat(installer.fences).as("the installer is given the fence records").isEqualTo(result.fences());
    }

    @Test
    @DisplayName("T-0522: a binding that no longer names this host, read after the replica is chosen, stops the "
            + "read-back before any epoch is opened, and it can run again")
    void aBindingThatMovedStopsBeforeTheEpochs() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(10L)));
        GatewayReadBack readBack = readBack(List.of(shard), List.of("r1"), new FakeInstaller(), false);
        java.util.concurrent.atomic.AtomicBoolean named = new java.util.concurrent.atomic.AtomicBoolean();
        readBack.checkBeforeEpochs(named::get);

        assertThatThrownBy(readBack::run).isInstanceOf(GatewayReadBack.NotNamed.class);
        assertThat(steps).as("no epoch opened").doesNotContain("s0.openEpoch");

        named.set(true);
        assertThat(readBack.run().replica()).isEqualTo("r1");
        assertThat(steps).contains("s0.openEpoch");
    }

    @Test
    @DisplayName("a second run does nothing and returns the first one's result")
    void aSecondRunReturnsTheFirstResult() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(10L)));
        GatewayReadBack readBack = readBack(List.of(shard), List.of("r1"), new FakeInstaller(), false);

        GatewayReadBack.Result first = readBack.run();
        int after = steps.size();

        assertThat(readBack.run()).isSameAs(first);
        assertThat(readBack.result()).isSameAs(first);
        assertThat(readBack.fences()).containsExactly(new RecordId(INCARNATION, 10L));
        assertThat(steps).hasSize(after);
    }

    @Test
    @DisplayName("nothing is fenced while no replica can be read: one that is not ready, one that does not "
            + "answer and an incomplete one are passed by, and asked again")
    void nothingIsFencedWithoutAReplica() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(false, false, 0L));
        replica("r1").headings.add(heading(true, true, 0L));
        replica("r2").headings.add(new Answer<>(Status.NO_ANSWER, null));
        replica("r2").headings.add(heading(true, false, 0L));
        replica("r2").states.add(new Answer<>(Status.OK, state(10L)));

        GatewayReadBack.Result result = readBack(List.of(shard), List.of("r1", "r2"), new FakeInstaller(), false)
                .run();

        assertThat(result.replica()).isEqualTo("r2");
        assertThat(steps.subList(0, 5)).as("every heading comes before the first epoch").containsExactly(
                "r1.heading", "r2.heading", "r1.heading", "r2.heading", "s0.openEpoch");
        assertThat(replica("r1").closed).as("a replica that is passed by is closed").isEqualTo(2);
    }

    @Test
    @DisplayName("a state whose own heading says that its replica has become incomplete is not installed: "
            + "another replica is chosen")
    void aStateOfAReplicaThatBecameIncompleteIsNotInstalled() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK,
                new State(new Heading(true, true, 0L, 0L, places(10L)), 77L, List.of(), List.of())));
        replica("r2").headings.add(heading(true, false, 0L));
        replica("r2").states.add(new Answer<>(Status.OK, state(10L)));
        FakeInstaller installer = new FakeInstaller();
        GatewayReadBack readBack = readBack(List.of(shard), List.of("r1", "r2"), installer, false);

        GatewayReadBack.Result result = readBack.run();

        assertThat(result.replica()).isEqualTo("r2");
        assertThat(replica("r1").closed).isEqualTo(1);
        readBack.close();
    }

    @Test
    @DisplayName("an incomplete replica is read when the operator allows it")
    void anIncompleteReplicaIsReadWhenAllowed() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, true, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(10L)));

        assertThat(readBack(List.of(shard), List.of("r1"), new FakeInstaller(), true).run().replica())
                .isEqualTo("r1");
    }

    @Test
    @DisplayName("a state is not taken until the replica is at the fence and its place covers what the shard keeps")
    void aStateIsTakenOnlyOnceItCoversTheKeptOutput() {
        FakeShard shard = new FakeShard("s0", 100L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.NOT_AT_FENCE, null));
        replica("r1").states.add(new Answer<>(Status.OK, state(99L)));
        replica("r1").states.add(new Answer<>(Status.OK, state(100L)));
        FakeInstaller installer = new FakeInstaller();

        GatewayReadBack.Result result = readBack(List.of(shard), List.of("r1"), installer, false).run();

        assertThat(installer.installs).as("the state behind the kept output was not built").isEqualTo(1);
        assertThat(result.places()).extracting(RecordId::recordNumber).containsExactly(100L);
        assertThat(steps).filteredOn(step -> step.startsWith("r1.state")).hasSize(3);
    }

    @Test
    @DisplayName("a replica that fails, or stays behind for too long, is left for another")
    void aReplicaThatFailsIsLeftForAnother() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.FAILED, null));
        replica("r2").headings.add(heading(true, false, 0L));
        replica("r2").states.add(new Answer<>(Status.OK, state(10L)));

        GatewayReadBack.Result result = readBack(List.of(shard), List.of("r1", "r2"), new FakeInstaller(), false)
                .run();

        assertThat(result.replica()).isEqualTo("r2");
        assertThat(replica("r1").closed).isEqualTo(1);
        assertThat(steps).filteredOn(step -> step.endsWith("openEpoch")).as("the epoch is opened once").hasSize(1);
    }

    @Test
    @DisplayName("a shard whose kept output is lost keeps again from its next record, and the state is asked again")
    void aLostHoldStartsAgainAtTheNextRecord() {
        FakeShard shard = new FakeShard("s0", 100L);
        shard.loseAtRelease = 1;
        shard.nextRecordAfter = 500L;
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(130L)));
        replica("r1").states.add(new Answer<>(Status.OK, state(499L)));
        replica("r1").states.add(new Answer<>(Status.OK, state(510L)));
        FakeInstaller installer = new FakeInstaller();

        GatewayReadBack.Result result = readBack(List.of(shard), List.of("r1"), installer, false).run();

        assertThat(result.attempts()).isEqualTo(2);
        assertThat(installer.resets).as("what the first answer built is dropped").isEqualTo(2);
        assertThat(installer.installs).as("the state behind the new hold was not built").isEqualTo(2);
        assertThat(steps).containsSubsequence("s0.release(130)", "s0.holdFromNextRecord", "reset", "install",
                "s0.release(510)", "done");
        assertThat(steps).filteredOn(step -> step.endsWith("openEpoch")).as("with the same epoch").hasSize(1);
    }

    @Test
    @DisplayName("a second shard whose kept output is lost after the first was released stops the gateway")
    void aLossAfterAnotherShardWasReleasedIsFatal() {
        FakeShard one = new FakeShard("s0", 100L);
        FakeShard two = new FakeShard("s1", 40L);
        two.loseAtRelease = 1;
        replica("r1").headings.add(heading(true, false, 0L, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(120L, 55L)));

        assertThatThrownBy(() -> readBack(List.of(one, two), List.of("r1"), new FakeInstaller(), false).run())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("shard 1");
    }

    @Test
    @DisplayName("a read-back gives up when the process is stopping, and one with no replica named is refused")
    void aStoppingProcessGivesUp() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(false, false, 0L));
        stopping.set(true);

        assertThatThrownBy(() -> readBack(List.of(shard), List.of("r1"), new FakeInstaller(), false).run())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("stopping");
        assertThat(steps).doesNotContain("s0.openEpoch");
        assertThatThrownBy(() -> readBack(List.of(shard), List.of(), new FakeInstaller(), false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.session.read-back.replicas");
    }

    @Test
    @DisplayName("a session's tail is asked of the replica that the read-back chose, over a connection of the "
            + "calling thread's own, and of the next one when that one does not answer")
    void aTailIsAskedOfAnotherReplicaWhenOneDoesNotAnswer() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(10L)));
        replica("r1").tails.add(new Answer<>(Status.NO_ANSWER, null));
        replica("r2").tails.add(new Answer<>(Status.BEHIND, null));
        replica("r2").tails.add(new Answer<>(Status.OK, List.of()));
        GatewayReadBack readBack = readBack(List.of(shard), List.of("r1", "r2"), new FakeInstaller(), false);
        readBack.run();
        assertThat(connects).containsExactly("r1");
        List<RecordId> places = List.of(new RecordId(INCARNATION, 12L));

        List<TailReport> tail = readBack.tail("FIRM1", places, System.nanoTime() + TEN_SECONDS);

        assertThat(tail).isNotNull().isEmpty();
        assertThat(steps).containsSubsequence("r1.tail(FIRM1)", "r2.tail(FIRM1)", "r2.tail(FIRM1)");
        assertThat(steps).filteredOn(step -> step.contains(".tail(")).hasSize(3);
        assertThat(connects).as("a connection for the tails, beside the read-back's own, then the next replica")
                .containsExactly("r1", "r1", "r2");
        assertThat(replica("r1").closed).as("the tail's connection; the read-back's own stays").isEqualTo(1);

        // The same thread asks again over the connection that it has.
        assertThat(readBack.tail("FIRM2", places, System.nanoTime() + TEN_SECONDS)).isNotNull();
        assertThat(connects).hasSize(3);

        steps.clear();
        assertThat(readBack.tail("FIRM1", places, System.nanoTime() - 1L)).as("no time to ask").isNull();
        assertThat(steps).isEmpty();
        readBack.close();
        assertThat(replica("r1").closed).as("the read-back's own connection").isEqualTo(2);
        assertThat(replica("r2").closed).as("the thread's connection for tails").isEqualTo(1);
        readBack.close();
        assertThat(replica("r2").closed).as("closed once").isEqualTo(1);
    }

    @Test
    @DisplayName("a tail is asked first of the replica that the read-back chose, not of the first one named, and "
            + "after the last one named the first is next")
    void aTailIsAskedFirstOfTheChosenReplica() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(new Answer<>(Status.NO_ANSWER, null));
        replica("r2").headings.add(heading(true, false, 0L));
        replica("r2").states.add(new Answer<>(Status.OK, state(10L)));
        replica("r2").tails.add(new Answer<>(Status.FAILED, null));
        replica("r1").tails.add(new Answer<>(Status.OK, List.of()));
        GatewayReadBack readBack = readBack(List.of(shard), List.of("r1", "r2"), new FakeInstaller(), false);
        assertThat(readBack.run().replica()).isEqualTo("r2");
        steps.clear();

        List<TailReport> tail = readBack.tail("FIRM1", places(12L), System.nanoTime() + TEN_SECONDS);

        assertThat(tail).isNotNull();
        assertThat(steps).containsExactly("r2.tail(FIRM1)", "r1.tail(FIRM1)");
    }

    @Test
    @DisplayName("a tail gives up at its deadline, by the read-back's own clock; before a read-back the first "
            + "replica named is asked")
    void aTailGivesUpAtItsDeadline() {
        replica("r1").tails.add(new Answer<>(Status.BEHIND, null));
        // A clock that moves a millisecond each time it is read.
        long[] now = {0L};
        GatewayReadBack readBack = new GatewayReadBack(List.of(), List.of("r1", "r2"), this::replica,
                new FakeInstaller(), 7, false, Duration.ZERO, Duration.ofSeconds(30), stopping::get,
                () -> now[0] += 1_000_000L);

        List<TailReport> tail = readBack.tail("FIRM1", places(12L), 5_000_000L);

        assertThat(tail).isNull();
        assertThat(steps).as("asked while the clock was before the deadline: it is read at 1 and 3 ms, and "
                + "again at 2 and 4 ms for the time that is left").containsExactly("r1.tail(FIRM1)", "r1.tail(FIRM1)");
        assertThat(tailTimeouts).as("3 ms were left, then 1 ms: with another replica to ask each gets half, "
                + "and two at least").containsExactly(2_000_000L, 2_000_000L);
        assertThat(replica("r1").closed).as("kept for the thread's next tail").isZero();
        readBack.close();
        assertThat(replica("r1").closed).isEqualTo(1);
    }

    @Test
    @DisplayName("a replica is asked for a tail with the time that is left until the deadline, by the "
            + "read-back's clock, and with two milliseconds when less is left")
    void aReplicaIsAskedWithTheTimeThatIsLeft() {
        replica("r1").tails.add(new Answer<>(Status.OK, List.of()));
        long[] now = {TimeUnit.SECONDS.toNanos(100)};
        GatewayReadBack readBack = new GatewayReadBack(List.of(), List.of("r1"), this::replica,
                new FakeInstaller(), 7, false, Duration.ZERO, Duration.ofSeconds(30), stopping::get, () -> now[0]);

        assertThat(readBack.tail("FIRM1", places(12L), now[0] + TimeUnit.SECONDS.toNanos(3))).isNotNull();
        assertThat(readBack.tail("FIRM1", places(12L), now[0] + TimeUnit.MILLISECONDS.toNanos(700))).isNotNull();
        assertThat(readBack.tail("FIRM1", places(12L), now[0] + 1L)).isNotNull();

        assertThat(tailTimeouts).as("three seconds are left, then 700 ms, then next to nothing")
                .containsExactly(TimeUnit.SECONDS.toNanos(3), TimeUnit.MILLISECONDS.toNanos(700),
                        TimeUnit.MILLISECONDS.toNanos(2));
    }

    @Test
    @DisplayName("a replica that is silent gets half of the time that is left: the next one is asked before the "
            + "deadline, and the tails after that are asked of it first")
    void aSilentReplicaLeavesTimeForTheNext() {
        long[] now = {0L};
        // The first replica is silent: each request to it uses up the whole time that it is given.
        replica("r1").silent = elapsed -> now[0] += elapsed;
        replica("r2").tails.add(new Answer<>(Status.OK, List.of()));
        replica("r2").tails.add(new Answer<>(Status.OK, List.of()));
        GatewayReadBack readBack = new GatewayReadBack(List.of(), List.of("r1", "r2"), this::replica,
                new FakeInstaller(), 7, false, Duration.ZERO, Duration.ofSeconds(30), stopping::get, () -> now[0]);

        assertThat(readBack.tail("FIRM1", places(12L), TimeUnit.SECONDS.toNanos(5))).isNotNull();

        assertThat(steps).containsExactly("r1.tail(FIRM1)", "r2.tail(FIRM1)");
        assertThat(tailTimeouts).as("half of five seconds, then half of what is left")
                .containsExactly(TimeUnit.MILLISECONDS.toNanos(2_500), TimeUnit.MILLISECONDS.toNanos(1_250));
        assertThat(replica("r1").closed).isEqualTo(1);

        steps.clear();
        assertThat(readBack.tail("FIRM2", places(12L), now[0] + TimeUnit.SECONDS.toNanos(5))).isNotNull();
        assertThat(steps).as("the next Logon does not wait for the silent one again").containsExactly("r2.tail(FIRM2)");
    }

    @Test
    @DisplayName("the time that is left shrinks with each ask")
    void theTimeThatIsLeftShrinks() {
        replica("r1").tails.add(new Answer<>(Status.BEHIND, null));
        replica("r1").tails.add(new Answer<>(Status.BEHIND, null));
        replica("r1").tails.add(new Answer<>(Status.OK, List.of()));
        // A clock that moves a second each time it is read: twice for each ask.
        long[] now = {0L};
        GatewayReadBack readBack = new GatewayReadBack(List.of(), List.of("r1"), this::replica,
                new FakeInstaller(), 7, false, Duration.ZERO, Duration.ofSeconds(30), stopping::get,
                () -> now[0] += TimeUnit.SECONDS.toNanos(1));

        assertThat(readBack.tail("FIRM1", places(12L), TimeUnit.SECONDS.toNanos(10))).isNotNull();

        assertThat(tailTimeouts).containsExactly(TimeUnit.SECONDS.toNanos(8), TimeUnit.SECONDS.toNanos(6),
                TimeUnit.SECONDS.toNanos(4));
    }

    @Test
    @DisplayName("a tail is asked again after at most two milliseconds, however long the read-back's pause is")
    void aTailIsAskedAgainSoon() {
        replica("r1").tails.add(new Answer<>(Status.BEHIND, null));
        replica("r1").tails.add(new Answer<>(Status.BEHIND, null));
        replica("r1").tails.add(new Answer<>(Status.BEHIND, null));
        replica("r1").tails.add(new Answer<>(Status.OK, List.of()));
        GatewayReadBack readBack = new GatewayReadBack(List.of(), List.of("r1"), this::replica,
                new FakeInstaller(), 7, false, Duration.ofSeconds(20), Duration.ofSeconds(30), stopping::get);
        long started = System.nanoTime();

        List<TailReport> tail = readBack.tail("FIRM1", places(12L), started + TimeUnit.SECONDS.toNanos(120));

        assertThat(tail).isNotNull();
        assertThat(steps).hasSize(4);
        assertThat(System.nanoTime() - started).as("three pauses of 20 s would take a minute")
                .isLessThan(TEN_SECONDS);
    }

    @Test
    @DisplayName("two threads ask for tails at once, each over a connection of its own: one whose replica does "
            + "not answer yet does not keep the other waiting; closing the read-back closes both connections")
    void twoThreadsAskAtOnce() throws Exception {
        CountDownLatch slowAsked = new CountDownLatch(1);
        CountDownLatch letSlowAnswer = new CountDownLatch(1);
        List<Thread> connectedBy = new CopyOnWriteArrayList<>();
        AtomicInteger closedConnections = new AtomicInteger();
        GatewayReadBack.ReplicaConnector connector = endpoint -> {
            connectedBy.add(Thread.currentThread());
            return new GatewayReadBack.Replica() {
                @Override
                public Answer<Heading> heading() {
                    return new Answer<>(Status.NO_ANSWER, null);
                }

                @Override
                public Answer<State> state(final int producerId, final List<RecordId> fences) {
                    return new Answer<>(Status.NO_ANSWER, null);
                }

                @Override
                public Answer<List<TailReport>> tail(final String senderCompId, final List<RecordId> places,
                        final long timeoutNanos) {
                    if ("SLOW".equals(senderCompId)) {
                        slowAsked.countDown();
                        try {
                            if (!letSlowAnswer.await(60, TimeUnit.SECONDS)) {
                                return new Answer<>(Status.NO_ANSWER, null);
                            }
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return new Answer<>(Status.NO_ANSWER, null);
                        }
                    }
                    return new Answer<>(Status.OK, List.of());
                }

                @Override
                public void close() {
                    closedConnections.incrementAndGet();
                }
            };
        };
        GatewayReadBack readBack = new GatewayReadBack(List.of(), List.of("r1"), connector, new FakeInstaller(), 7,
                false, PAUSE, Duration.ofSeconds(30), stopping::get);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            Future<List<TailReport>> slow = threads.submit(() -> readBack.tail("SLOW", places(12L), deadline));
            assertThat(slowAsked.await(10, TimeUnit.SECONDS)).isTrue();

            Future<List<TailReport>> fast = threads.submit(() -> readBack.tail("FAST", places(12L), deadline));

            assertThat(fast.get(10, TimeUnit.SECONDS)).as("answered while the other thread's replica is still "
                    + "asked").isNotNull();
            assertThat(slow.isDone()).isFalse();
            letSlowAnswer.countDown();
            assertThat(slow.get(10, TimeUnit.SECONDS)).isNotNull();
            assertThat(connectedBy).as("a connection for each thread").hasSize(2).doesNotHaveDuplicates()
                    .doesNotContain(Thread.currentThread());
            assertThat(closedConnections).hasValue(0);

            readBack.close();
            assertThat(closedConnections).as("the threads' connections are closed with the read-back").hasValue(2);
            readBack.close();
            assertThat(closedConnections).hasValue(2);
        } finally {
            letSlowAnswer.countDown();
            threads.shutdownNow();
        }
    }

    @Test
    @DisplayName("no state is asked while a shard's hold has not started, and an answer with no state, or of "
            + "another number of shards, is not built: the replica is asked again")
    void aStateIsAskedOnlyOnceEveryHoldHasStarted() {
        FakeShard shard = new FakeShard("s0", 100L);
        shard.heldUnknownFor = 3;
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, null));
        replica("r1").states.add(new Answer<>(Status.OK, state(120L, 55L)));
        replica("r1").states.add(new Answer<>(Status.OK, state(100L)));
        FakeInstaller installer = new FakeInstaller();

        GatewayReadBack.Result result = readBack(List.of(shard), List.of("r1"), installer, false).run();

        assertThat(shard.heldUnknownFor).as("the hold's start was waited for").isZero();
        assertThat(steps).filteredOn(step -> step.startsWith("r1.state")).as("asked only with the start known")
                .hasSize(3);
        assertThat(installer.installs).as("only the state of this venue's one shard was built").isEqualTo(1);
        assertThat(result.places()).extracting(RecordId::recordNumber).containsExactly(100L);
        assertThat(replica("r1").closed).as("a replica that waits is not left").isZero();
    }

    @Test
    @DisplayName("a replica that is not at the fence for longer than the change time is left for another")
    void aReplicaThatStaysBehindIsLeftForAnother() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.NOT_AT_FENCE, null));
        replica("r2").headings.add(heading(true, false, 0L));
        replica("r2").states.add(new Answer<>(Status.OK, state(10L)));
        // A clock that moves a millisecond each time it is read: the change time is 20 of them.
        long[] now = {0L};
        GatewayReadBack readBack = new GatewayReadBack(List.of(shard), List.of("r1", "r2"), this::replica,
                new FakeInstaller(), 7, false, PAUSE, Duration.ofMillis(20), stopping::get,
                () -> now[0] += 1_000_000L);

        GatewayReadBack.Result result = readBack.run();

        assertThat(result.replica()).isEqualTo("r2");
        assertThat(replica("r1").closed).isEqualTo(1);
        assertThat(steps).filteredOn(step -> step.startsWith("r1.state")).as("asked while the time allowed")
                .hasSizeGreaterThan(1);
        assertThat(steps).filteredOn(step -> step.endsWith("openEpoch")).as("the epoch is opened once").hasSize(1);
        assertThat(result.millis()).as("by the read-back's own clock").isPositive();
    }

    @Test
    @DisplayName("the read-back waits until the shard's consumer thread has made a release and a new hold")
    void theReadBackWaitsForTheConsumerThread() {
        FakeShard shard = new FakeShard("s0", 100L);
        shard.lag = 3;
        shard.loseAtRelease = 1;
        shard.nextRecordAfter = 500L;
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(130L)));
        replica("r1").states.add(new Answer<>(Status.OK, state(510L)));
        FakeInstaller installer = new FakeInstaller();

        GatewayReadBack.Result result = readBack(List.of(shard), List.of("r1"), installer, false).run();

        assertThat(result.attempts()).isEqualTo(2);
        assertThat(steps).containsSubsequence("s0.release(130)", "s0.holdFromNextRecord", "r1.state(7, [100])",
                "reset", "install", "s0.release(510)", "done");
        assertThat(shard.holding).as("released before the read-back is done").isFalse();
        assertThat(shard.heldAfter).isEqualTo(500L);
    }

    @Test
    @DisplayName("a read-back that waits for a release gives up when the process is stopping")
    void aStopWhileWaitingForARelease() {
        FakeShard shard = new FakeShard("s0", 100L) {
            @Override
            public void release(final long place) {
                steps.add("s0.release(" + place + ")");
                stopping.set(true); // the consumer thread never makes the release
            }
        };
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(130L)));

        assertThatThrownBy(() -> readBack(List.of(shard), List.of("r1"), new FakeInstaller(), false).run())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("stopping");
        assertThat(steps).contains("s0.release(130)").doesNotContain("done");
    }

    @Test
    @DisplayName("a replica that stays behind a tail's places five hundred times is left for another, an answer "
            + "with no tail is not taken, and a stopping process is asked for no tail")
    void aTailFromAReplicaThatStaysBehind() {
        FakeShard shard = new FakeShard("s0", 10L);
        replica("r1").headings.add(heading(true, false, 0L));
        replica("r1").states.add(new Answer<>(Status.OK, state(10L)));
        replica("r1").tails.add(new Answer<>(Status.BEHIND, null));
        replica("r2").tails.add(new Answer<>(Status.OK, null));
        replica("r2").tails.add(new Answer<>(Status.OK, List.of()));
        GatewayReadBack readBack = new GatewayReadBack(List.of(shard), List.of("r1", "r2"), this::replica,
                new FakeInstaller(), 7, false, Duration.ZERO, Duration.ofSeconds(30), stopping::get);
        readBack.run();
        List<RecordId> places = List.of(new RecordId(INCARNATION, 12L));

        List<TailReport> tail = readBack.tail("FIRM1", places, System.nanoTime() + TimeUnit.SECONDS.toNanos(60));

        assertThat(tail).isNotNull().isEmpty();
        assertThat(steps).filteredOn("r1.tail(FIRM1)"::equals).as("five hundred times each time it is asked")
                .hasSize(1_000);
        assertThat(steps).filteredOn("r2.tail(FIRM1)"::equals).hasSize(2);
        assertThat(replica("r1").closed).isEqualTo(2);
        assertThat(replica("r2").closed).as("left after its answer with no tail, then kept").isEqualTo(1);

        steps.clear();
        stopping.set(true);
        assertThat(readBack.tail("FIRM1", places, System.nanoTime() + TimeUnit.SECONDS.toNanos(60))).isNull();
        assertThat(steps).as("no replica is asked").isEmpty();
    }

    private GatewayReadBack readBack(final List<? extends GatewayReadBack.Shard> shards, final List<String> endpoints,
            final GatewayReadBack.Installer installer, final boolean allowIncomplete) {
        return new GatewayReadBack(List.copyOf(shards), endpoints, this::connect, installer, 7, allowIncomplete,
                PAUSE, Duration.ofSeconds(30), stopping::get);
    }

    /// A connection to a replica: every connection to one endpoint is the same fake.
    private FakeReplica connect(final String endpoint) {
        connects.add(endpoint);
        return replica(endpoint);
    }

    private FakeReplica replica(final String endpoint) {
        return replicas.computeIfAbsent(endpoint, FakeReplica::new);
    }

    private static Answer<Heading> heading(final boolean ready, final boolean incomplete, final long... places) {
        return new Answer<>(Status.OK, new Heading(ready, incomplete, 0L, 0L, places(places)));
    }

    private static State state(final long... places) {
        return new State(new Heading(true, false, 0L, 0L, places(places)), 77L, List.of(), List.of());
    }

    private static List<RecordId> places(final long... numbers) {
        List<RecordId> places = new ArrayList<>();
        for (final long number : numbers) {
            places.add(new RecordId(INCARNATION, number));
        }
        return places;
    }

    /// A shard that applies each request at once, as the consumer thread would.
    private class FakeShard implements GatewayReadBack.Shard {
        private final String name;
        private final long fence;
        private long heldAfter = -1L;
        private boolean holding = true;
        private boolean lost;
        /// The release (counted from 1) at which the kept output is found lost; 0 for never.
        private int loseAtRelease;
        private int releases;
        private long nextRecordAfter;
        /// How many times the hold's start is asked before it is known; 0 for at once.
        private int heldUnknownFor;
        /// How many times the shard is asked before it makes a release or a new hold, as a consumer
        /// thread that has not polled yet; 0 for at once.
        private int lag;
        private int waitsLeft;
        private Runnable change = () -> { };

        FakeShard(final String nameArg, final long fenceArg) {
            this.name = nameArg;
            this.fence = fenceArg;
        }

        @Override
        public void openEpoch(final long timeoutNanos) {
            steps.add(name + ".openEpoch");
        }

        @Override
        public long fenceRecord() {
            return fence;
        }

        @Override
        public long fenceIncarnation() {
            return INCARNATION;
        }

        @Override
        public void holdFrom(final long afterRecord) {
            steps.add(name + ".holdFrom(" + afterRecord + ")");
            heldAfter = afterRecord;
        }

        @Override
        public void holdFromNextRecord() {
            steps.add(name + ".holdFromNextRecord");
            make(() -> {
                lost = false;
                heldAfter = nextRecordAfter;
            });
        }

        @Override
        public long heldAfter() {
            if (heldUnknownFor > 0) {
                heldUnknownFor--;
                return -1L;
            }
            return heldAfter;
        }

        @Override
        public boolean heldLost() {
            polled();
            return lost;
        }

        @Override
        public void release(final long place) {
            steps.add(name + ".release(" + place + ")");
            boolean lose = ++releases == loseAtRelease;
            make(() -> {
                if (lose) {
                    lost = true;
                } else {
                    holding = false;
                }
            });
        }

        @Override
        public boolean holding() {
            polled();
            return holding;
        }

        private void make(final Runnable changeArg) {
            if (lag == 0) {
                changeArg.run();
            } else {
                waitsLeft = lag;
                change = changeArg;
            }
        }

        private void polled() {
            if (waitsLeft > 0 && --waitsLeft == 0) {
                change.run();
            }
        }
    }

    /// A replica that gives its answers in the order the test queued them; the last one again after.
    private final class FakeReplica implements GatewayReadBack.Replica {
        private final String endpoint;
        private final Deque<Answer<Heading>> headings = new ArrayDeque<>();
        private final Deque<Answer<State>> states = new ArrayDeque<>();
        private final Deque<Answer<List<TailReport>>> tails = new ArrayDeque<>();
        /// Set for a replica that does not answer a tail: it is given the time that the request waited.
        private @Nullable LongConsumer silent;
        private int closed;

        FakeReplica(final String endpointArg) {
            this.endpoint = endpointArg;
        }

        @Override
        public Answer<Heading> heading() {
            steps.add(endpoint + ".heading");
            return next(headings, new Answer<>(Status.NO_ANSWER, null));
        }

        @Override
        public Answer<State> state(final int producerId, final List<RecordId> fences) {
            steps.add(endpoint + ".state(" + producerId + ", " + fences.stream().map(RecordId::recordNumber).toList()
                    + ")");
            return next(states, new Answer<>(Status.NO_ANSWER, null));
        }

        @Override
        public Answer<List<TailReport>> tail(final String senderCompId, final List<RecordId> places,
                final long timeoutNanos) {
            steps.add(endpoint + ".tail(" + senderCompId + ")");
            tailTimeouts.add(timeoutNanos);
            LongConsumer waited = silent;
            if (waited != null) {
                waited.accept(timeoutNanos);
                return new Answer<>(Status.NO_ANSWER, null);
            }
            return next(tails, new Answer<>(Status.NO_ANSWER, null));
        }

        @Override
        public void close() {
            closed++;
        }

        private static <T> T next(final Deque<T> queue, final T none) {
            if (queue.isEmpty()) {
                return none;
            }
            return queue.size() == 1 ? queue.peek() : queue.poll();
        }
    }

    private final class FakeInstaller implements GatewayReadBack.Installer {
        private int resets;
        private int installs;
        private List<RecordId> fences = List.of();

        @Override
        public void reset() {
            steps.add("reset");
            resets++;
        }

        @Override
        public void install(final State state, final List<RecordId> fencesArg) {
            steps.add("install");
            installs++;
            fences = fencesArg;
        }

        @Override
        public void done() {
            steps.add("done");
        }
    }
}
