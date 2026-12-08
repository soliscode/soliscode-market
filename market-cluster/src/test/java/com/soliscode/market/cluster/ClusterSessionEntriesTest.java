/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0543 (ADR 056, sections 2 and 4) — on real clusters: a producer that has sent a shard nothing
/// for a while says that it is alive; a session's logon and logoff reach every shard, and a
/// suspended order's end its instrument's shard, in order while the instrument cuts over; and a
/// consumer whose first record the leader's ring no longer holds is told so, and stops asking.
@Tag("cluster-spike")
class ClusterSessionEntriesTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final int RESEND_MS = 2_000;
    private static final long ALIVE_NANOS = Duration.ofMillis(200).toNanos();

    @Test
    @DisplayName("an idle producer with an epoch says that it is alive; one with no epoch, or a busy one, does not")
    void anIdleProducerWithAnEpochSaysThatItIsAlive() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-alive"), 3,
                new SpikeVenue(1, 1 << 12), "backoff", RESEND_MS, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            List<Integer> idleOutcomes = new ArrayList<>();
            ClusterCommandClient idle = cluster.client(1, (request, outcome, command) -> idleOutcomes.add(outcome));
            ClusterCommandClient unopened = cluster.client(2, (request, outcome, command) -> { });
            ClusterCommandClient busy = cluster.client(3, (request, outcome, command) -> { });
            idle.aliveEvery(ALIVE_NANOS);
            unopened.aliveEvery(ALIVE_NANOS);
            busy.aliveEvery(ALIVE_NANOS);
            Runnable work = () -> {
                idle.poll();
                unopened.poll();
                busy.poll();
            };
            idle.openEpoch();
            SpikeCluster.await(() -> idle.epoch() != 0 && unopened.incarnation() != 0L, TIMEOUT, work,
                    "the idle producer's epoch");
            assertThat(idle.requestNumber()).as("it has sent no request").isZero();

            // For a second and a half the busy producer sends an order every 20 ms, and the others nothing.
            long orders = 0;
            long nextOrder = System.nanoTime();
            long until = System.nanoTime() + Duration.ofMillis(1_500).toNanos();
            while (System.nanoTime() < until) {
                if (System.nanoTime() - nextOrder >= 0) {
                    assertThat(busy.send(order(++orders))).isEqualTo(orders);
                    nextOrder += Duration.ofMillis(20).toNanos();
                }
                work.run();
            }
            idle.aliveEvery(0L);
            unopened.aliveEvery(0L);
            busy.aliveEvery(0L);
            SpikeCluster.await(() -> idle.unacknowledged() == 0 && busy.unacknowledged() == 0, TIMEOUT, work,
                    "the acknowledgements");

            long alives = idle.requestNumber();
            assertThat(alives).as("alive entries of the idle producer in 1.5 s, one after each 200 ms of silence")
                    .isBetween(3L, 8L);
            assertThat(idleOutcomes).as("each is applied").hasSize((int) alives).containsOnly(
                    ClusterProtocol.APPLIED);
            assertThat(unopened.requestNumber()).as("a producer with no epoch sends none").isZero();
            assertThat(unopened.epoch()).as("and is given no epoch for it").isZero();
            assertThat(busy.requestNumber()).as("a busy producer sends none: only its orders").isEqualTo(orders);

            UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
            long aliveRecords = 0;
            long fenceRecords = 0;
            for (long number = 1; number <= service.eventNumber(); number++) {
                service.outputRecord(number, record);
                int kind = ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET));
                aliveRecords += kind == ClusterProtocol.OUT_ALIVE ? 1 : 0;
                fenceRecords += kind == ClusterProtocol.OUT_FENCE ? 1 : 0;
            }
            assertThat(aliveRecords).as("one record for each alive entry").isEqualTo(alives);
            assertThat(fenceRecords).as("the idle and the busy producer's grants").isEqualTo(2L);

            // With the interval set to none, it sends none.
            SpikeCluster.pause(3 * 200);
            work.run();
            assertThat(idle.requestNumber()).isEqualTo(alives);
            idle.close();
            unopened.close();
            busy.close();
        }
    }

    @Test
    @DisplayName("a producer with unacknowledged requests still adds an alive entry after the interval: it is queued")
    void anAliveEntryIsQueuedBehindUnacknowledgedRequests() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-alive-queued"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            assertThat(client.send(order(1))).isEqualTo(1L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "its order");

            // The shard loses its majority: what the client sends now stays unacknowledged.
            cluster.stop((leader + 1) % 3);
            cluster.stop((leader + 2) % 3);
            assertThat(client.send(order(2))).isEqualTo(2L);
            client.aliveEvery(ALIVE_NANOS);
            long until = System.nanoTime() + 5 * ALIVE_NANOS;
            while (System.nanoTime() < until) {
                client.poll();
            }
            assertThat(client.acknowledgedThrough()).as("nothing is acknowledged meanwhile").isEqualTo(1L);
            assertThat(client.requestNumber()).as("the order, and an alive entry after each interval of silence")
                    .isBetween(4L, 7L);
            assertThat(client.unacknowledged()).as("each is kept in the outbox, behind the order")
                    .isEqualTo(client.requestNumber() - 1);
            client.aliveEvery(0L);
            client.close();
        }
    }

    @Test
    @DisplayName("a transport set to say that it is alive does so, in each shard that it has an epoch in")
    void aTransportSaysThatItIsAlive() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-alive-transport"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            try (ClusterSessionTransport gateway = transport(cluster, 1, 0)) {
                gateway.aliveEvery(ALIVE_NANOS);
                gateway.openEpoch(TIMEOUT.toNanos());
                SpikeCluster.await(() -> gateway.acknowledgedThrough() >= 2L, TIMEOUT, () -> drain(gateway),
                        "two alive entries");
                assertThat(kindOf(cluster.service(leader), cluster.service(leader).eventNumber()))
                        .isEqualTo(ClusterProtocol.OUT_ALIVE);
            }
        }
    }

    @Test
    @DisplayName("T-0513: a gateway that holds its output reads from its fence record, keeps what follows, "
            + "and takes it after its place when it is released")
    void aGatewayHoldsItsOutputFromItsFenceUntilItIsReleased() {
        // A ring of 16 records: the output is past its first record after a handful of orders, so
        // a consumer that asked for it from record 1 would be refused.
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-hold-release"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 4)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            for (int i = 1; i <= 60; i++) {
                assertThat(client.send(order(i))).isEqualTo(i);
            }
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the orders");

            try (ClusterSessionTransport gateway = transport(cluster, 3, 0)) {
                gateway.holdOutput(1_000L);
                List<Long> delivered = new ArrayList<>();
                Runnable work = () -> {
                    client.poll();
                    MatchingEvent event;
                    while ((event = gateway.poll()) != null) {
                        delivered.add(event.streamEventId() & 0xFFFF_FFFF_FFFFL);
                    }
                };
                // Before it knows where to start it asks the leader for nothing.
                long until = System.nanoTime() + Duration.ofMillis(300).toNanos();
                while (System.nanoTime() < until) {
                    work.run();
                }
                assertThat(service.replayRefusals()).as("it asked for no record before its start").isZero();
                assertThat(gateway.heldAfter()).isEqualTo(-1L);
                assertThat(gateway.holding()).isTrue();

                gateway.openEpoch(TIMEOUT.toNanos());
                long fence = gateway.fenceRecord();
                assertThat(fence).isEqualTo(service.eventNumber());
                assertThat(gateway.fenceIncarnation()).as("the fence record's identity").isNotZero()
                        .isEqualTo(service.incarnation());
                gateway.holdFrom(fence);
                SpikeCluster.await(() -> gateway.heldAfter() == fence, TIMEOUT, work, "the hold");

                // Two orders that the gateway's state will already hold, then three that it will not.
                client.send(order(61));
                client.send(order(62));
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "two orders");
                long place = service.eventNumber();
                client.send(order(63));
                client.send(order(64));
                client.send(order(65));
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "three more");
                long last = service.eventNumber();
                until = System.nanoTime() + Duration.ofMillis(300).toNanos();
                while (System.nanoTime() < until) {
                    work.run();
                }
                assertThat(delivered).as("nothing is given to the consumer while it holds").isEmpty();
                assertThat(gateway.drainedThrough(fence)).as("held events are not drained").isFalse();
                assertThat(gateway.heldOverflowed()).isFalse();
                assertThat(service.replayRefusals()).isZero();

                gateway.release(place);
                SpikeCluster.await(() -> gateway.drainedThrough(last), TIMEOUT, work, "the kept events");
                assertThat(gateway.holding()).isFalse();
                assertThat(delivered).as("only the events after the place, in order").isNotEmpty().isSorted()
                        .allMatch(number -> number > place && number <= last);
                int kept = delivered.size();

                // Then the stream goes on.
                client.send(order(66));
                SpikeCluster.await(() -> delivered.size() > kept, TIMEOUT, work, "a live event");
                assertThat(delivered.get(kept)).isGreaterThan(last);
                assertThatThrownBy(() -> gateway.holdFrom(1L)).as("a released transport holds no more")
                        .isInstanceOf(IllegalStateException.class);
            }
            client.close();
        }
    }

    @Test
    @DisplayName("T-0513: an event at or before the place of a release that the reader delivers only after the "
            + "release is never given to the consumer; the events after the place are")
    void anEventAtOrBeforeThePlaceThatArrivesAfterTheReleaseIsDropped() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-release-ahead"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            try (ClusterSessionTransport gateway = transport(cluster, 3, 0)) {
                gateway.holdOutput(1_000L);
                List<Long> delivered = new ArrayList<>();
                Runnable work = () -> {
                    client.poll();
                    MatchingEvent event;
                    while ((event = gateway.poll()) != null) {
                        delivered.add(event.streamEventId() & 0xFFFF_FFFF_FFFFL);
                    }
                };
                gateway.openEpoch(TIMEOUT.toNanos());
                long fence = gateway.fenceRecord();
                gateway.holdFrom(fence);
                SpikeCluster.await(() -> gateway.heldAfter() == fence, TIMEOUT, work, "the hold");

                // From here the gateway's transport is not polled: its reader stays behind the shard.
                client.send(order(1));
                client.send(order(2));
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "two orders");
                long place = service.eventNumber();
                assertThat(place).as("the two orders made events after the fence").isGreaterThan(fence);
                client.send(order(3));
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "a third order");
                long last = service.eventNumber();
                assertThat(last).isGreaterThan(place);

                // The state was built as of a place that the reader has not reached: the release is made at
                // the next poll, with nothing kept, and the events up to the place arrive after it.
                gateway.release(place);
                SpikeCluster.await(() -> gateway.drainedThrough(last), TIMEOUT, work, "the events");

                assertThat(gateway.holding()).isFalse();
                assertThat(delivered).as("the state holds the events up to the place already: only those after "
                        + "it are given").isNotEmpty().isSorted().allMatch(number -> number > place && number <= last);
                int given = delivered.size();
                client.send(order(4));
                SpikeCluster.await(() -> delivered.size() > given, TIMEOUT, work, "a live event");
                assertThat(delivered.get(given)).as("then the stream goes on").isGreaterThan(last);
            }
            client.close();
        }
    }

    @Test
    @DisplayName("T-0513: a release that was asked for the hold before is not made for a hold that starts again, "
            + "and what was kept is taken before more of the stream is read")
    void aReleaseOfTheHoldBeforeIsNotMadeAndTheKeptEventsGoFirst() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-hold-stale-release"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            try (AutoCloseable closing = client::close; ClusterSessionTransport gateway = transport(cluster, 3, 0)) {
                gateway.holdOutput(1_000L);
                List<Long> delivered = new ArrayList<>();
                Runnable work = () -> {
                    client.poll();
                    MatchingEvent event;
                    while ((event = gateway.poll()) != null) {
                        delivered.add(event.streamEventId() & 0xFFFF_FFFF_FFFFL);
                    }
                };
                gateway.openEpoch(TIMEOUT.toNanos());
                long fence = gateway.fenceRecord();
                gateway.holdFrom(fence);
                SpikeCluster.await(() -> gateway.heldAfter() == fence, TIMEOUT, work, "the hold");

                // A release is asked, and before the consumer thread makes it the hold starts again.
                gateway.release(fence);
                gateway.holdFromNextRecord();
                // Orders go on until a record arrives: one that the leader published before this
                // consumer's image was connected never arrives, and a hold that starts at the next
                // record does not ask for it.
                int sent = 0;
                long startBy = System.nanoTime() + TIMEOUT.toNanos();
                while (!(gateway.heldAfter() >= 0 && client.unacknowledged() == 0)) {
                    assertThat(System.nanoTime()).as("the hold that started again: held after %s, unacknowledged %s",
                            gateway.heldAfter(), client.unacknowledged()).isLessThan(startBy);
                    if (client.unacknowledged() == 0 && gateway.heldAfter() < 0) {
                        client.send(order(++sent));
                    }
                    work.run();
                }
                long until = System.nanoTime() + Duration.ofMillis(300).toNanos();
                while (System.nanoTime() < until) {
                    work.run();
                }
                assertThat(gateway.holding()).as("the release of the hold before is not made").isTrue();
                assertThat(delivered).isEmpty();

                // Many events are kept; once released they are all taken, in order, while more arrive.
                for (int i = sent + 1; i <= sent + 200; i++) {
                    client.send(order(i));
                }
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the orders");
                long after = gateway.heldAfter();
                gateway.release(after);
                for (int i = sent + 201; i <= sent + 400; i++) {
                    client.send(order(i));
                    work.run();
                }
                SpikeCluster.await(() -> client.unacknowledged() == 0
                        && gateway.drainedThrough(service.eventNumber()), TIMEOUT, work, "every event");
                assertThat(delivered).as("every event after the hold's start, once and in order").isSorted()
                        .doesNotHaveDuplicates().allMatch(number -> number > after);
                assertThat(delivered.size()).as("an event for each order").isGreaterThanOrEqualTo(400);
            } catch (final Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    @Test
    @DisplayName("T-0513: more events than may be kept are dropped, and the hold starts again at the next record")
    void aHoldThatOverflowsStartsAgainAtTheNextRecord() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-hold-overflow"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            try (ClusterSessionTransport gateway = transport(cluster, 3, 0)) {
                gateway.holdOutput(2L);
                List<Long> delivered = new ArrayList<>();
                Runnable work = () -> {
                    client.poll();
                    MatchingEvent event;
                    while ((event = gateway.poll()) != null) {
                        delivered.add(event.streamEventId() & 0xFFFF_FFFF_FFFFL);
                    }
                };
                gateway.openEpoch(TIMEOUT.toNanos());
                gateway.holdFrom(gateway.fenceRecord());
                for (int i = 1; i <= 5; i++) {
                    client.send(order(i));
                }
                SpikeCluster.await(gateway::heldOverflowed, TIMEOUT, work, "the overflow");
                assertThatThrownBy(() -> gateway.release(-1L)).isInstanceOf(IllegalArgumentException.class);
                // Every one of those events has arrived, and was dropped, before the hold starts again.
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the orders");
                long settle = System.nanoTime() + Duration.ofMillis(500).toNanos();
                while (System.nanoTime() < settle) {
                    work.run();
                }

                gateway.holdFromNextRecord();
                SpikeCluster.await(() -> !gateway.heldOverflowed(), TIMEOUT, work, "the new hold");
                client.send(order(6));
                SpikeCluster.await(() -> gateway.heldAfter() >= 0, TIMEOUT, work, "the next record");
                long after = gateway.heldAfter();
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "one order");

                gateway.release(after);
                SpikeCluster.await(() -> !delivered.isEmpty(), TIMEOUT, work, "the kept event");
                assertThat(delivered).as("the events from the new start on").allMatch(number -> number > after);
            }
            client.close();
        }
    }

    @Test
    @DisplayName("T-0513: a hold from a record that the leader's ring no longer holds loses what was kept, is not "
            + "released, and starts again at the next record")
    void aHoldBehindTheLeadersRingIsLostAndStartsAgain() {
        // A ring of 16 records: the output is past its second record after a handful of orders.
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-hold-refused"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 4)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            for (int i = 1; i <= 60; i++) {
                assertThat(client.send(order(i))).isEqualTo(i);
            }
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the orders");

            try (ClusterSessionTransport gateway = transport(cluster, 3, 0)) {
                gateway.holdOutput(1_000L);
                int[] lost = {0};
                gateway.onOutputLost(() -> lost[0]++);
                List<Long> delivered = new ArrayList<>();
                Runnable work = () -> {
                    client.poll();
                    MatchingEvent event;
                    while ((event = gateway.poll()) != null) {
                        delivered.add(event.streamEventId() & 0xFFFF_FFFF_FFFFL);
                    }
                };
                gateway.openEpoch(TIMEOUT.toNanos());
                long fence = gateway.fenceRecord();

                // The gateway asks for the output after record 1, which the leader refuses.
                gateway.holdFrom(1L);
                SpikeCluster.await(gateway::heldOverflowed, TIMEOUT, work, "the hold's loss");
                assertThat(service.replayRefusals()).as("the leader refused the hold's first record").isPositive();
                assertThat(gateway.holding()).isTrue();

                // What was kept is not whole: a release is not made, and the transport holds on.
                gateway.release(fence);
                long until = System.nanoTime() + Duration.ofMillis(300).toNanos();
                while (System.nanoTime() < until) {
                    work.run();
                }
                assertThat(gateway.holding()).as("a lost hold is not released").isTrue();
                assertThat(gateway.heldOverflowed()).isTrue();
                assertThat(delivered).as("nothing is given to the consumer of a lost hold").isEmpty();
                assertThat(lost[0]).as("a hole during the hold is the hold's loss, not the consumer's").isZero();

                // The read-back starts again: the hold is whole from the next record on.
                gateway.holdFromNextRecord();
                SpikeCluster.await(() -> !gateway.heldOverflowed(), TIMEOUT, work, "the new hold");
                client.send(order(61));
                SpikeCluster.await(() -> gateway.heldAfter() >= 0, TIMEOUT, work, "the next record");
                long after = gateway.heldAfter();
                assertThat(after).as("the new hold starts after the fence, not at record 1")
                        .isGreaterThanOrEqualTo(fence);
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "one order");

                gateway.release(after);
                SpikeCluster.await(() -> !delivered.isEmpty(), TIMEOUT, work, "the kept event");
                assertThat(gateway.holding()).isFalse();
                assertThat(delivered).as("the events from the new start on").allMatch(number -> number > after);
                assertThat(lost[0]).isZero();
            }
            client.close();
        }
    }

    @Test
    @DisplayName("a consumer whose first record the leader's ring no longer holds is told so, and stops asking")
    void aConsumerBehindTheLeadersRingIsToldAndStopsAsking() {
        // A ring of 16 records: the output is past its first record after a handful of orders.
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("entries-replay-refused"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 4)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            for (int i = 1; i <= 60; i++) {
                assertThat(client.send(order(i))).isEqualTo(i);
            }
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the orders");
            long records = service.eventNumber();
            long oldest = records - 15;
            assertThat(service.replayRefusals()).isZero();

            // A consumer that starts now asks for the output from its first record.
            try (ClusterSessionTransport consumer = transport(cluster, 0, 0)) {
                int[] delivered = {0};
                Runnable work = () -> {
                    client.poll();
                    while (consumer.poll() != null) {
                        delivered[0]++;
                    }
                };
                SpikeCluster.await(() -> consumer.refusedFrom() == 1L, TIMEOUT, work, "the leader's refusal");
                assertThat(service.replayRefusals()).isPositive();
                long settle = System.nanoTime() + Duration.ofMillis(200).toNanos();
                while (System.nanoTime() < settle) {
                    work.run(); // an answer to a request that was already on its way
                }

                // It is not given the ring's oldest records in place of the ones it asked for, and it
                // does not ask again: the hole cannot be filled from the leader.
                long refusals = service.replayRefusals();
                long until = System.nanoTime() + Duration.ofMillis(500).toNanos();
                while (System.nanoTime() < until) {
                    work.run();
                }
                assertThat(service.replayRefusals()).as("requests refused while the consumer waited")
                        .isEqualTo(refusals);
                assertThat(delivered[0]).as("nothing was published for the refused request").isZero();
                assertThat(consumer.refusedFrom()).isEqualTo(1L);

                // New records do not make it ask again either: they are held behind the hole.
                assertThat(client.send(order(61))).isEqualTo(61L);
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "one more order");
                until = System.nanoTime() + Duration.ofMillis(300).toNanos();
                while (System.nanoTime() < until) {
                    work.run();
                }
                assertThat(service.replayRefusals()).isEqualTo(refusals);
                assertThat(delivered[0]).isZero();
            }

            // The answer names the first record asked for and the oldest that the ring holds; a
            // request from that one on is served.
            List<long[]> answers = new ArrayList<>();
            List<Long> served = new ArrayList<>();
            ClusterCommandClient asker = cluster.client(0, (request, outcome, command) -> { });
            asker.onReplayRefused((from, ringOldest) -> answers.add(new long[] {from, ringOldest}));
            try (OutputStreamReader<MatchingEvent> reader = new OutputStreamReader<>(cluster.clientAeron(),
                    cluster.outputChannel(),
                    SpikeCluster.OUTPUT_STREAM_ID, new MatchingEventReader(), (number, command,
                            event) -> served.add(number),
                    (from, to) -> true)) {
                reader.startAtFirstRecordReceived();
                Runnable work = () -> {
                    asker.poll();
                    reader.poll(256);
                };
                long last = service.eventNumber();
                long ringOldest = last - 15;
                assertThat(ringOldest).isGreaterThan(oldest);
                SpikeCluster.await(reader::isConnected, TIMEOUT, work, "the reader's image");
                assertThat(asker.requestReplay(ringOldest - 1, Long.MAX_VALUE)).isTrue();
                SpikeCluster.await(() -> !answers.isEmpty(), TIMEOUT, work, "the refusal");
                assertThat(answers.get(0)).containsExactly(ringOldest - 1, ringOldest);
                assertThat(served).as("nothing was published for it").isEmpty();

                assertThat(asker.requestReplay(ringOldest, Long.MAX_VALUE)).isTrue();
                SpikeCluster.await(() -> reader.lastEventNumber() == last, TIMEOUT, work, "the ring's records");
                assertThat(answers).as("a request that the ring holds is not refused").hasSize(1);
                assertThat(served).isNotEmpty().allMatch(number -> number >= ringOldest);
            }
            asker.close();
            client.close();
        }
    }

    @Test
    @DisplayName("a session's entry reaches every shard, and a suspended order's end its instrument's, held in a move")
    void aSessionEntryReachesEveryShardAndAnEndItsInstrumentsShard() {
        try (SpikeCluster one = new SpikeCluster(SpikeCluster.workDir("entries-shard-0"), 3,
                new SpikeVenue(new int[] {1, 2}, 1 << 10, 0), "backoff", RESEND_MS, 1 << 10);
                SpikeCluster two = new SpikeCluster(SpikeCluster.workDir("entries-shard-1"), 3,
                        new SpikeVenue(new int[] {3}, 1 << 10, 1), "backoff", RESEND_MS, 1 << 10)) {
            int leaderOne = one.awaitLeader(TIMEOUT);
            int leaderTwo = two.awaitLeader(TIMEOUT);
            MatchingClusteredService first = one.service(leaderOne);
            MatchingClusteredService second = two.service(leaderTwo);
            try (ShardedClusterTransport venue = new ShardedClusterTransport(
                    new ClusterSessionTransport[] {transport(one, 1, 0), transport(two, 1, 1)},
                    new int[] {0, 0, 0, 1})) {
                Runnable work = () -> {
                    while (venue.poll() != null) {
                        Thread.onSpinWait();
                    }
                };
                Runnable acknowledged = () -> SpikeCluster.await(() -> venue.shard(0).unacknowledged() == 0
                        && venue.shard(1).unacknowledged() == 0, TIMEOUT, work, "the acknowledgements");

                // A session's logon and logoff are entries in every shard.
                assertThat(venue.sendSession(true, 4, "SENDER-L", 21L)).isTrue();
                acknowledged.run();
                assertThat(kinds(first)).as("shard 0: the incarnation, the grant, the logon").containsExactly(
                        ClusterProtocol.OUT_INCARNATION, ClusterProtocol.OUT_FENCE, ClusterProtocol.OUT_SESSION);
                assertThat(kinds(second)).as("shard 1: the same").containsExactly(
                        ClusterProtocol.OUT_INCARNATION, ClusterProtocol.OUT_FENCE, ClusterProtocol.OUT_SESSION);
                assertThat(venue.shard(0).epoch()).as("each shard gave its own epoch").isPositive();
                assertThat(venue.shard(1).epoch()).isPositive();

                // A suspended order's end goes to its instrument's shard alone.
                assertThat(venue.sendSuspendedEnd(3, 9_003L, ClusterProtocol.END_EXPIRED, "", 0L)).isTrue();
                acknowledged.run();
                assertThat(kinds(second)).endsWith(ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_SUSPENDED_END);
                assertThat(kinds(first)).as("nothing of it in the other shard").hasSize(3);

                // While instrument 1 cuts over, its requests are held: a suspended order, its end, an
                // order and another end, in that order. (The shard refuses the fence: nothing is copied.)
                UnsafeBuffer fence = new UnsafeBuffer(new byte[4]);
                fence.putInt(0, 1);
                venue.holdAndSend(1, ClusterProtocol.MIGRATE_FENCE, fence, 0, 4);
                acknowledged.run();
                long sentBefore = venue.shard(0).requestNumber();
                long recordsBefore = first.eventNumber();
                ClientBlock block = new ClientBlock();
                assertThat(block.encode(ClientBlock.TYPE_SUSPENDED, context(9_101L, "CL-S"), "ACC", "SENDER-L", "S"))
                        .isTrue();
                assertThat(venue.sendSuspended(1, block, 31L)).isTrue();
                assertThat(venue.sendSuspendedEnd(1, 9_101L, ClusterProtocol.END_CANCELLED, "CXL-é-9101", 32L))
                        .isTrue();
                assertThat(block.encode(ClientBlock.TYPE_ORDER, context(9_102L, "CL-O"), "ACC", "SENDER-L", null))
                        .isTrue();
                assertThat(venue.send(order(9_102L), block, 33L)).isTrue();
                assertThat(venue.sendSuspendedEnd(1, 9_100L, ClusterProtocol.END_EXPIRED, "", 0L)).isTrue();
                // A session's entry is not an instrument's: it is not held, and reaches both shards.
                assertThat(venue.sendSession(false, 4, "SENDER-L", 34L)).isTrue();
                acknowledged.run();
                assertThat(venue.shard(0).requestNumber()).as("only the logoff left: the instrument's are held")
                        .isEqualTo(sentBefore + 1);
                assertThat(kinds(first)).endsWith(ClusterProtocol.OUT_SESSION);
                assertThat(first.eventNumber()).isEqualTo(recordsBefore + 1);
                assertThat(kinds(second)).endsWith(ClusterProtocol.OUT_SUSPENDED_END, ClusterProtocol.OUT_SESSION);

                venue.releaseInPlace(1);
                SpikeCluster.await(() -> venue.shard(0).requestNumber() == sentBefore + 5
                        && venue.shard(0).unacknowledged() == 0, TIMEOUT, work, "the held requests");
                long records = first.eventNumber();
                MatchingClusterOutputRecordingTest.awaitRecorded(one, leaderOne, records, work);

                // The entries of shard 0's log after the logoff, as a reader with blocks gives them.
                List<String> entries = new ArrayList<>();
                long position = -1L;
                for (final MatchingClusterClientBlockTest.Read read : MatchingClusterClientBlockTest.read(one,
                        leaderOne, null, records, work)) {
                    if (read.place().recordNumber() > recordsBefore + 1 && read.place().logPosition() != position) {
                        entries.add(describe(read.entry()));
                    }
                    position = read.place().logPosition();
                }
                assertThat(entries).as("the held requests, in the order sent, each with its client sequence number, "
                        + "and the held end with its cancel's ClOrdID")
                        .containsExactly("suspended 9101 seq 31", "end 9101 reason " + ClusterProtocol.END_CANCELLED
                                + " [CXL-é-9101] seq 32", "order 9102 seq 33", "end 9100 reason "
                                + ClusterProtocol.END_EXPIRED + " [] seq 0");
            }
        }
    }

    private static String describe(final ClientBlockReader.Entry entry) {
        ClientBlock.Order block = entry.block();
        ClientBlockReader.SuspendedEnd end = entry.end();
        String sequence = " seq " + entry.clientSequence();
        if (end != null) {
            return "end " + end.orderId() + " reason " + end.reason() + " [" + end.clOrdId() + "]" + sequence;
        }
        if (block != null) {
            return (block.type() == ClientBlock.TYPE_SUSPENDED ? "suspended " : "order ") + block.order().orderId()
                    + sequence;
        }
        return "kind " + entry.kind() + sequence;
    }

    /// The kinds of a shard's output records, in order.
    private static List<Integer> kinds(final MatchingClusteredService service) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        List<Integer> kinds = new ArrayList<>();
        for (long number = 1; number <= service.eventNumber(); number++) {
            service.outputRecord(number, record);
            kinds.add(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)));
        }
        return kinds;
    }

    private static int kindOf(final MatchingClusteredService service, final long recordNumber) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        service.outputRecord(recordNumber, record);
        return ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET));
    }

    private static void drain(final ClusterSessionTransport transport) {
        while (transport.poll() != null) {
            Thread.onSpinWait();
        }
    }

    private static ClusterSessionTransport transport(final SpikeCluster cluster, final int producer,
            final int shard) {
        return ClusterSessionTransport.connect(cluster.clientAeron(), cluster.clientAeronDirectory(),
                cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0", cluster.outputChannel(),
                ClusterProtocol.OUTPUT_STREAM_ID, producer, Duration.ofMillis(RESEND_MS).toNanos(), shard);
    }

    private static OrderContext context(final long orderId, final String clOrdId) {
        return new OrderContext(orderId, clOrdId, 1, 1, 0, 2, 0, 1_000L, 10L, 0L, 0L, 1, 1, 0L, 0L, null, 0L, (byte) 0,
                0, 0L, 0);
    }

    private static MutableMatchingCommand order(final long orderId) {
        MutableMatchingCommand command = new MutableMatchingCommand();
        command.commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1).instrumentId(1).orderId(orderId)
                .side(0).orderType(OrderType.LIMIT.wireValue()).price(1_000).quantity(10).accountId(1).firmId(1)
                .clOrdId("");
        return command;
    }
}
