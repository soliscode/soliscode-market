/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.SpikeCluster;
import com.soliscode.market.cluster.SpikeVenue;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055) — replicas on two real shards of three members each. The orders are a script
/// whose outcome is known from the script alone, so what a replica must hold is worked out here and
/// not from anything that the shards report.
@Tag("integration")
class ReplicaClusterTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int BUY = 0;
    private static final int SELL = 1;

    /// What the test expects of an open order: its key, its block, and its quantities.
    record Expected(String sender, String clOrdId, byte[] block, long open, long done, boolean suspended,
            boolean replaced) {

        @Override
        public String toString() {
            return sender + "/" + clOrdId + " open " + open + " done " + done + (suspended ? " suspended" : "")
                    + (replaced ? " replaced" : "") + " block " + block.length + "#" + Arrays.hashCode(block);
        }
    }

    /// One shard: its cluster, a client that sends the script, and what the script leaves open.
    static final class Shard implements AutoCloseable {
        private final SpikeCluster cluster;
        private final ClusterCommandClient client;
        private final ClientBlock block = new ClientBlock();
        private final Map<Long, Expected> open = new TreeMap<>();

        Shard(final String name, final int[] instruments, final int shard) {
            this.cluster = new SpikeCluster(SpikeCluster.workDir(name), 3, new SpikeVenue(instruments, 1 << 10,
                    shard), "backoff", 2_000, 1 << 12, 64 * 1024);
            cluster.awaitLeader(TIMEOUT);
            this.client = cluster.client(1 + shard, 1, (request, outcome, command) -> { });
        }

        ShardSource source() {
            return new ShardSource(List.of(SpikeCluster.host(), SpikeCluster.host(), SpikeCluster.host()),
                    cluster.basePort());
        }

        /// A new limit order, with its client block. The test's own view of it is `open`.
        void order(final long orderId, final int session, final String sender, final String clOrdId,
                final int instrument, final int side, final long price, final long quantity, final int type) {
            int tif = TimeInForce.GTC.wireValue();
            OrderContext context = new OrderContext(orderId, clOrdId, instrument, session, side,
                    type, tif, price, quantity, 0L, 0L, 7, 3, 0L, 1_700_000_000_000_000_000L
                    + orderId, null, 0L, (byte) 0, 0, 0L, 0);
            assertThat(block.encode(ClientBlock.TYPE_ORDER, context, "ACC-" + orderId, sender, null)).isTrue();
            byte[] bytes = Arrays.copyOf(block.bytes(), block.length());
            MutableMatchingCommand command = new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue())
                    .sessionId(session).instrumentId(instrument).orderId(orderId).side(side)
                    .orderType(type).timeInForce(tif).price(price).quantity(quantity)
                    .accountId(7).firmId(3).clOrdId(clOrdId);
            SpikeCluster.await(() -> client.send(command, bytes, bytes.length) > 0, TIMEOUT, client::poll, "room");
            open.put(orderId, new Expected(sender, clOrdId, bytes, quantity, 0, false, false));
        }

        void suspended(final long orderId, final String sender, final String clOrdId, final long quantity) {
            OrderContext context = new OrderContext(orderId, clOrdId, 1, 1, BUY, OrderType.LIMIT.wireValue(),
                    TimeInForce.DAY.wireValue(), 1_000L, quantity, 0L, 0L, 7, 3, 0L, 1L, null, 0L, (byte) 0, 0, 0L, 0);
            assertThat(block.encode(ClientBlock.TYPE_SUSPENDED, context, null, sender, "S")).isTrue();
            byte[] bytes = Arrays.copyOf(block.bytes(), block.length());
            SpikeCluster.await(() -> client.sendSuspended(bytes, bytes.length) > 0, TIMEOUT, client::poll, "room");
            open.put(orderId, new Expected(sender, clOrdId, bytes, quantity, 0, true, false));
        }

        void send(final MutableMatchingCommand command) {
            SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, client::poll, "room");
        }

        void cancel(final long orderId, final int instrument) {
            send(new MutableMatchingCommand().commandType(CommandType.CANCEL.wireValue()).sessionId(1)
                    .instrumentId(instrument).orderId(orderId).clOrdId("X-" + orderId));
            open.remove(orderId);
        }

        void replace(final long orderId, final int instrument, final int side, final long price,
                final long quantity, final String clOrdId) {
            send(new MutableMatchingCommand().commandType(CommandType.CANCEL_REPLACE.wireValue()).sessionId(1)
                    .instrumentId(instrument).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                    .price(price).quantity(quantity).accountId(7).firmId(3).clOrdId(clOrdId));
            Expected was = open.get(orderId);
            open.put(orderId, new Expected(was.sender(), clOrdId, was.block(), quantity, was.done(), false, true));
        }

        void cancelAll(final int session, final int instrument, final long... orderIds) {
            send(new MutableMatchingCommand().commandType(CommandType.CANCEL_ALL.wireValue()).sessionId(session)
                    .instrumentId(instrument));
            for (final long orderId : orderIds) {
                open.remove(orderId);
            }
        }

        /// The script says that an order was filled for a quantity.
        void filled(final long orderId, final long quantity) {
            Expected was = open.get(orderId);
            if (was.open() == quantity) {
                open.remove(orderId);
            } else {
                open.put(orderId, new Expected(was.sender(), was.clOrdId(), was.block(), was.open() - quantity,
                        was.done() + quantity, was.suspended(), was.replaced()));
            }
        }

        /// The script says that an order ended without resting (an IOC's remainder).
        void ended(final long orderId) {
            open.remove(orderId);
        }

        long records() {
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the acknowledgements");
            return cluster.service(cluster.awaitLeader(TIMEOUT)).eventNumber();
        }

        @Override
        public void close() {
            client.close();
            cluster.close();
        }
    }

    private static ReplicaSettings settings(final Path dir, final Shard zero, final Shard one, final int replay,
            final int checkpoint, final List<String> peers) {
        return new ReplicaSettings(dir, List.of(zero.source(), one.source()), Duration.ofHours(1),
                Duration.ofMillis(20), Duration.ofHours(24), zero.cluster.clientAeronDirectory(),
                SpikeCluster.host() + ":" + zero.cluster.sparePort(replay), SpikeCluster.host() + ":0",
                SpikeCluster.host() + ":0", SpikeCluster.host() + ":" + zero.cluster.sparePort(checkpoint), peers,
                dir.resolve("ready"));
    }

    /// Waits until a replica has applied each shard's records up to the given numbers, and gives
    /// what it then holds, as the test's `Expected`.
    private static List<String> held(final Replica replica, final Shard zero, final Shard one) {
        long[] through = {zero.records(), one.records()};
        Runnable work = () -> {
            zero.client.poll();
            one.client.poll();
            assertThat(replica.stoppedBecause()).as("the replica stopped").isNull();
        };
        try {
            SpikeCluster.await(() -> reached(replica, 0, through[0]) && reached(replica, 1, through[1]), TIMEOUT,
                    work, "the replica to apply shard 0 to record " + through[0] + " and shard 1 to " + through[1]);
        } catch (final IllegalStateException e) {
            throw new IllegalStateException(e.getMessage() + "; it is at " + replica.place(0) + " (member "
                    + replica.member(0) + ", " + replica.held(0) + " held) and " + replica.place(1) + " (member "
                    + replica.member(1) + ", " + replica.held(1) + " held), waiting for " + replica.waitingFor()
                    + "; its thread is at " + stackOf("aggregation-replica") + "; members of shard 0: "
                    + surveys(zero) + "; of shard 1: " + surveys(one), e);
        }
        List<String> held = new ArrayList<>();
        assertThat(replica.inspect(records -> {
            for (final OrderRecord record : records.all()) {
                held.add(record.shard() + ": " + new Expected(record.senderCompId(), record.clOrdId(), record.block(),
                        record.openQuantity(), record.doneQuantity(), record.suspended(), record.replaced()));
            }
        }, TIMEOUT.toNanos())).isTrue();
        return held;
    }

    private static String surveys(final Shard shard) {
        StringBuilder out = new StringBuilder();
        for (int member = 0; member < 3; member++) {
            try (io.aeron.archive.client.AeronArchive archive = shard.cluster.archive(member)) {
                out.append(member).append('=').append(com.soliscode.market.cluster.MemberRecordings.survey(archive,
                        shard.cluster.replayChannel(member), 4390 + member)).append(' ');
            } catch (final RuntimeException e) {
                out.append(member).append('=').append(e).append(' ');
            }
        }
        return out.toString();
    }

    private static String stackOf(final String threadName) {
        for (final Map.Entry<Thread, StackTraceElement[]> thread : Thread.getAllStackTraces().entrySet()) {
            if (thread.getKey().getName().equals(threadName)) {
                return Arrays.toString(Arrays.copyOf(thread.getValue(), Math.min(12, thread.getValue().length)));
            }
        }
        return "(no such thread)";
    }

    private static boolean reached(final Replica replica, final int shard, final long recordNumber) {
        var place = replica.place(shard);
        return place != null && place.recordNumber() >= recordNumber;
    }

    private static List<String> expected(final Shard zero, final Shard one) {
        List<String> expected = new ArrayList<>();
        zero.open.values().forEach(order -> expected.add("0: " + order));
        one.open.values().forEach(order -> expected.add("1: " + order));
        return expected;
    }

    /// The script on shard 0 (instruments 1 and 2) and shard 1 (instrument 3).
    private static void script(final Shard zero, final Shard one) {
        int limit = OrderType.LIMIT.wireValue();
        // A rests and is hit three times: a resting order's fills, whose reports carry no done quantity.
        zero.order(100, 1, "S1", "A", 1, BUY, 1_000, 100, limit);
        zero.order(101, 2, "S2", "B", 1, SELL, 1_000, 30, limit);
        zero.filled(100, 30);
        zero.filled(101, 30);
        zero.order(102, 2, "S2", "C", 1, SELL, 1_000, 30, limit);
        zero.filled(100, 30);
        zero.filled(102, 30);
        // D rests and is replaced: a new ClOrdID and quantity. Two sessions use the ClOrdID "A".
        zero.order(103, 1, "S1", "D", 1, BUY, 990, 50, limit);
        zero.replace(103, 1, BUY, 980, 40, "D2");
        zero.order(104, 2, "S2", "A", 1, SELL, 1_050, 10, limit);
        // E rests and is cancelled. F is an IOC (an order type here) that finds nothing: its remainder is cancelled.
        zero.order(105, 1, "S1", "E", 1, SELL, 1_060, 10, limit);
        zero.cancel(105, 1);
        zero.order(106, 1, "S1", "F", 1, BUY, 900, 20, OrderType.IOC.wireValue());
        zero.ended(106);
        // G enters suspended. H, I and J are one session's orders, cancelled by one cancel of all.
        zero.suspended(107, "S1", "G", 25);
        zero.order(108, 9, "S9", "H", 2, BUY, 950, 5, limit);
        zero.order(109, 9, "S9", "I", 2, BUY, 951, 6, limit);
        zero.order(110, 9, "S9", "J", 2, BUY, 952, 7, limit);
        zero.cancelAll(9, 2, 108, 109, 110);
        // K hits A again; L rests. M is a replace that fills whole.
        zero.order(111, 2, "S2", "K", 1, SELL, 1_000, 20, limit);
        zero.filled(100, 20);
        zero.filled(111, 20);
        zero.order(112, 1, "S1", "L", 1, BUY, 970, 10, limit);
        zero.order(113, 2, "S2", "M", 1, SELL, 1_040, 20, limit);
        zero.replace(113, 1, SELL, 1_000, 20, "M2");
        zero.filled(100, 20);
        zero.filled(113, 20);
        // Shard 1 has orders of its own, one with shard 0's order id 100: an order id is a shard's.
        one.order(100, 1, "S1", "N", 3, BUY, 1_000, 5, limit);
        one.order(200, 2, "S2", "O", 3, SELL, 1_000, 2, limit);
        one.filled(100, 2);
        one.filled(200, 2);
    }

    @Test
    @DisplayName("a replica whose checkpoint is of another log stops reading every shard, says why, and is "
            + "not ready")
    void aCheckpointOfAnotherLogStopsTheReplica() {
        Path dir = SpikeCluster.workDir("replica-other-log");
        org.agrona.IoUtil.delete(dir.toFile(), true);
        try (Shard zero = new Shard("replica-other-log-0", new int[] {1, 2}, 0);
                Shard one = new Shard("replica-other-log-1", new int[] {3}, 1)) {
            zero.order(100, 1, "S1", "A", 1, BUY, 1_000, 100, OrderType.LIMIT.wireValue());
            zero.records();
            // A checkpoint whose place in shard 0 is of a log with another first incarnation.
            OrderRecords other = new OrderRecords(2);
            other.applied(0, new com.soliscode.market.cluster.OutputRecordingScan.Place(0x0DDL, 0x0DDL, 0, 3, 1, 3,
                    512));
            new CheckpointStore(dir.resolve("a"), Duration.ofHours(24)).write(other);

            Replica replica = new Replica(settings(dir.resolve("a"), zero, one, 0, 2, List.of()));
            replica.start();
            try {
                SpikeCluster.await(() -> replica.stoppedBecause() != null, TIMEOUT, zero.client::poll,
                        "the replica to stop");
                assertThat(replica.stoppedBecause()).contains("shard 0").contains("another");
                assertThat(replica.ready()).isFalse();
                assertThat(dir.resolve("a").resolve("ready")).doesNotExist();
                assertThat(replica.store().checkpoints()).as("no checkpoint is written after the stop").hasSize(1);
            } finally {
                replica.close();
            }
        }
    }

    @Test
    @DisplayName("a checkpoint whose place the member has not recorded yet: the replica waits, is not ready, "
            + "and applies nothing")
    void aPlaceAheadOfTheRecordingIsWaitedFor() {
        Path dir = SpikeCluster.workDir("replica-place-ahead");
        org.agrona.IoUtil.delete(dir.toFile(), true);
        try (Shard zero = new Shard("replica-place-ahead-0", new int[] {1, 2}, 0);
                Shard one = new Shard("replica-place-ahead-1", new int[] {3}, 1)) {
            zero.order(100, 1, "S1", "A", 1, BUY, 1_000, 100, OrderType.LIMIT.wireValue());
            // A real place of shard 0, from a replica that has read it.
            Replica reader = new Replica(settings(dir.resolve("a"), zero, one, 0, 2, List.of()));
            reader.start();
            com.soliscode.market.cluster.OutputRecordingScan.Place real;
            try {
                held(reader, zero, one);
                real = reader.place(0);
            } finally {
                reader.close();
            }
            // The same log and incarnation, a thousand records further on than any member has.
            OrderRecords ahead = new OrderRecords(2);
            ahead.applied(0, new com.soliscode.market.cluster.OutputRecordingScan.Place(real.firstIncarnation(),
                    real.incarnation(), real.shard(), real.commandNumber() + 1_000, 1, real.recordNumber() + 1_000,
                    real.logPosition() + 1_000_000));
            new CheckpointStore(dir.resolve("b"), Duration.ofHours(24)).write(ahead);

            Replica replica = new Replica(settings(dir.resolve("b"), zero, one, 1, 3, List.of()));
            replica.start();
            try {
                SpikeCluster.await(() -> replica.waitingFor() != null
                        && replica.waitingFor().contains("has not reached the replica's place"), TIMEOUT,
                        zero.client::poll, "the replica to wait for its place: " + replica.waitingFor());
                assertThat(replica.ready()).as("a place that was not found is not a shard caught up with").isFalse();
                assertThat(dir.resolve("b").resolve("ready")).doesNotExist();
                assertThat(replica.stoppedBecause()).isNull();
                assertThat(replica.place(0).recordNumber()).as("nothing was applied")
                        .isEqualTo(real.recordNumber() + 1_000);
            } finally {
                replica.close();
            }
        }
    }

    @Test
    @DisplayName("a replica moves when the member that it reads stops, goes back to the rule's member when it "
            + "returns, and never reads the leader; its records stay right through an election")
    void theReplicaMovesBetweenFollowers() {
        Path dir = SpikeCluster.workDir("replica-moves");
        org.agrona.IoUtil.delete(dir.toFile(), true);
        int limit = OrderType.LIMIT.wireValue();
        try (Shard zero = new Shard("replica-moves-0", new int[] {1, 2}, 0);
                Shard one = new Shard("replica-moves-1", new int[] {3}, 1)) {
            Replica replica = new Replica(settings(dir.resolve("a"), zero, one, 0, 2, List.of()));
            replica.start();
            try {
                zero.order(100, 1, "S1", "A", 1, BUY, 1_000, 100, limit);
                assertThat(held(replica, zero, one)).containsExactlyElementsOf(expected(zero, one));
                int leader = zero.cluster.awaitLeader(TIMEOUT);
                int byRule = leader == 2 ? 1 : 2;
                int other = 3 - leader - byRule;
                // The highest member that is not the leader. A replica that started before that member
                // had named its log reads the other follower first, and returns at the rule's interval.
                SpikeCluster.await(() -> replica.member(0) == byRule, TIMEOUT, zero.client::poll,
                        "the replica to read member " + byRule + ", the highest that is not the leader");
                long movesBefore = replica.moves(0);

                // The member that is read stops: the replica moves to the other follower, and reads on.
                zero.cluster.stop(byRule);
                zero.order(101, 2, "S2", "B", 1, SELL, 1_000, 30, limit);
                zero.filled(100, 30);
                zero.filled(101, 30);
                assertThat(held(replica, zero, one)).containsExactlyElementsOf(expected(zero, one));
                assertThat(replica.member(0)).isEqualTo(other);
                assertThat(replica.moves(0)).isEqualTo(movesBefore + 1);

                // It comes back and catches up: within the rule's interval the replica returns to it.
                zero.cluster.restart(byRule);
                zero.order(102, 2, "S2", "C", 1, SELL, 1_000, 30, limit);
                zero.filled(100, 30);
                zero.filled(102, 30);
                SpikeCluster.await(() -> replica.member(0) == byRule, TIMEOUT, zero.client::poll,
                        "the replica to go back to member " + byRule);
                assertThat(held(replica, zero, one)).containsExactlyElementsOf(expected(zero, one));

                // The leader stops. Whichever member leads next, the replica does not read it.
                zero.cluster.stop(leader);
                int next = zero.cluster.awaitLeader(TIMEOUT);
                zero.order(103, 1, "S1", "D", 1, BUY, 990, 50, limit);
                assertThat(held(replica, zero, one)).containsExactlyElementsOf(expected(zero, one));
                assertThat(replica.member(0)).isNotEqualTo(next).isNotEqualTo(leader).isNotNegative();
                assertThat(replica.stoppedBecause()).isNull();
                // A reader of the records that throws fails by itself: the replica reads on.
                assertThat(replica.inspect(records -> {
                    throw new IllegalArgumentException("a reader's own fault");
                }, TIMEOUT.toNanos())).isFalse();
                assertThat(replica.stoppedBecause()).isNull();
                assertThat(held(replica, zero, one)).containsExactlyElementsOf(expected(zero, one));
            } finally {
                replica.close();
            }
        }
    }

    @Test
    @DisplayName("a replica holds exactly the open orders, as sent and with their quantities; a second replica "
            + "copies its checkpoint, and at the same places their checkpoints are equal byte for byte")
    void recordsAreTheOpenOrdersAndReplicasAgree() throws IOException {
        Path dir = SpikeCluster.workDir("replicas");
        org.agrona.IoUtil.delete(dir.toFile(), true); // checkpoints of an earlier run are of other logs
        try (Shard zero = new Shard("replica-shard-0", new int[] {1, 2}, 0);
                Shard one = new Shard("replica-shard-1", new int[] {3}, 1)) {
            script(zero, one);
            Replica first = new Replica(settings(dir.resolve("a"), zero, one, 0, 2, List.of()));
            first.start();
            try {
                assertThat(held(first, zero, one)).containsExactlyElementsOf(expected(zero, one));
                assertThat(expected(zero, one)).as("the script leaves orders open on both shards").hasSize(5);
                SpikeCluster.await(first::ready, TIMEOUT, zero.client::poll, "the first replica to be ready");
                assertThat(dir.resolve("a").resolve("ready")).hasContent("READY\n");

                first.checkpointNow();
                SpikeCluster.await(() -> first.checkpoints() == 1, TIMEOUT, zero.client::poll, "a checkpoint");
                Path firstFile = first.store().newest();

                // A second replica with an empty directory copies the first one's checkpoint.
                Replica second = new Replica(settings(dir.resolve("b"), zero, one, 1, 3,
                        List.of(SpikeCluster.host() + ":" + zero.cluster.sparePort(2))));
                second.start();
                try {
                    assertThat(held(second, zero, one)).containsExactlyElementsOf(expected(zero, one));
                    assertThat(second.store().checkpoints()).as("the copy is the second replica's first checkpoint")
                            .hasSize(1);
                    assertThat(Files.readAllBytes(second.store().newest())).isEqualTo(Files.readAllBytes(firstFile));

                    // More orders: P sells into the best bid, which is the replaced D2 at 980, and a new
                    // order rests on shard 1. Both replicas read on.
                    zero.order(114, 2, "S2", "P", 1, SELL, 970, 4, OrderType.LIMIT.wireValue());
                    zero.filled(103, 4);
                    zero.filled(114, 4);
                    one.order(201, 1, "S1", "Q", 3, BUY, 990, 9, OrderType.LIMIT.wireValue());
                    assertThat(held(first, zero, one)).containsExactlyElementsOf(expected(zero, one));
                    assertThat(held(second, zero, one)).containsExactlyElementsOf(expected(zero, one));

                    first.checkpointNow();
                    second.checkpointNow();
                    SpikeCluster.await(() -> first.checkpoints() == 2 && second.checkpoints() == 1, TIMEOUT,
                            zero.client::poll, "both checkpoints");
                    assertThat(Files.readAllBytes(second.store().newest()))
                            .as("equal places, equal bytes").isEqualTo(Files.readAllBytes(first.store().newest()));
                    // Every replica reads the same follower, once each has applied the rule again.
                    SpikeCluster.await(() -> first.member(0) >= 0 && first.member(0) == second.member(0), TIMEOUT,
                            zero.client::poll, "both replicas to read the same member of shard 0");
                    assertThat(first.member(0)).isNotEqualTo(zero.cluster.awaitLeader(TIMEOUT));
                } finally {
                    second.close();
                }
            } finally {
                first.close();
            }
            // After a clean stop a replica starts from its own checkpoint and holds the same records.
            Replica again = new Replica(settings(dir.resolve("a"), zero, one, 0, 2, List.of()));
            again.start();
            try {
                assertThat(held(again, zero, one)).containsExactlyElementsOf(expected(zero, one));
            } finally {
                again.close();
            }
        }
    }
}
