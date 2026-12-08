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
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.ReadBackProtocol.Answer;
import com.soliscode.market.aggregation.ReadBackProtocol.Heading;
import com.soliscode.market.aggregation.ReadBackProtocol.RecordId;
import com.soliscode.market.aggregation.ReadBackProtocol.State;
import com.soliscode.market.aggregation.ReadBackProtocol.Status;
import com.soliscode.market.aggregation.ReadBackProtocol.TailReport;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.MatchingEventReader;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.SpikeCluster;
import com.soliscode.market.cluster.SpikeVenue;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.Aeron;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055) — replicas on two real shards of three members each. The orders are a script
/// whose outcome is known from the script alone, so what a replica must hold is worked out here and
/// not from anything that the shards report.
@Tag("integration")
class ReplicaClusterTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int BUY = 0;
    private static final int SELL = 1;
    /// T-0543: the gateway of both shards in the read-back test, and another gateway.
    private static final int GATEWAY = 7;
    private static final int OTHER_GATEWAY = 8;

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
        private final int producer;
        private final ClientBlock block = new ClientBlock();
        private final Map<Long, Expected> open = new TreeMap<>();
        /// T-0543: the orders that another gateway than this shard's own sent.
        private final Set<Long> ofOthers = new TreeSet<>();
        private final List<ClusterCommandClient> others = new ArrayList<>();
        private ClusterCommandClient client;
        private long sequence = 1;

        Shard(final String name, final int[] instruments, final int shard) {
            this(name, instruments, shard, 1 + shard);
        }

        /// A shard whose gateway has the given producer id.
        Shard(final String name, final int[] instruments, final int shard, final int producerArg) {
            this.cluster = new SpikeCluster(SpikeCluster.workDir(name), 3, new SpikeVenue(instruments, 1 << 10,
                    shard), "backoff", 2_000, 1 << 12, 64 * 1024);
            cluster.awaitLeader(TIMEOUT);
            this.producer = producerArg;
            this.client = cluster.client(producerArg, (request, outcome, command) -> { });
        }

        /// T-0543: runs a part of the script as another gateway: its orders are that producer's.
        void as(final int otherProducer, final Runnable part) {
            ClusterCommandClient own = client;
            // The script's order is the log's: what this shard's gateway has sent is applied first.
            SpikeCluster.await(() -> own.unacknowledged() == 0, TIMEOUT, own::poll, "the gateway's requests");
            Set<Long> before = new TreeSet<>(open.keySet());
            client = cluster.client(otherProducer, (request, outcome, command) -> { });
            others.add(client);
            try {
                part.run();
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the other gateway");
            } finally {
                client = own;
            }
            open.keySet().stream().filter(orderId -> !before.contains(orderId)).forEach(ofOthers::add);
        }

        /// T-0543: a second process of this shard's gateway opens its epoch: the fence. The first
        /// one sends nothing more.
        void takeOver() {
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the old gateway's requests");
            ClusterCommandClient successor = cluster.client(producer, (request, outcome, command) -> { });
            successor.openEpoch();
            SpikeCluster.await(() -> successor.epoch() != 0, TIMEOUT, successor::poll, "the successor's epoch");
            assertThat(successor.epoch()).isGreaterThan(client.epoch());
            others.add(client);
            client = successor;
        }

        /// T-0543: this gateway's fence record in the shard, by its identity.
        RecordId fence() {
            assertThat(client.fenceRecord()).as("the gateway has an epoch").isPositive();
            return new RecordId(client.logIncarnation(), client.fenceRecord());
        }

        void logon(final int session, final String sender) {
            long number = sequence++;
            SpikeCluster.await(() -> client.sendSession(true, session, sender, number) > 0, TIMEOUT, client::poll,
                    "room");
        }

        void logoff(final int session, final String sender) {
            long number = sequence++;
            SpikeCluster.await(() -> client.sendSession(false, session, sender, number) > 0, TIMEOUT, client::poll,
                    "room");
        }

        /// T-0543: a gateway's replace of a resting order that has no fill, with its block: the
        /// order as it is after the replace.
        void replaceWithBlock(final long orderId, final int session, final int instrument, final int side,
                final long price, final long quantity, final String clOrdId) {
            int type = OrderType.LIMIT.wireValue();
            int tif = TimeInForce.GTC.wireValue();
            Expected was = open.get(orderId);
            OrderContext context = new OrderContext(orderId, clOrdId, instrument, session, side, type, tif, price,
                    quantity, 0L, 0L, 7, 3, 0L, 1_700_000_000_000_000_000L + orderId, null, 0L, (byte) 0, 0, 0L, 0);
            assertThat(block.encode(ClientBlock.TYPE_REPLACE, context, "ACC-" + orderId, was.sender(), null)).isTrue();
            block.counted(price * quantity);
            byte[] bytes = Arrays.copyOf(block.bytes(), block.length());
            MutableMatchingCommand command = new MutableMatchingCommand()
                    .commandType(CommandType.CANCEL_REPLACE.wireValue()).sessionId(session).instrumentId(instrument)
                    .orderId(orderId).side(side).orderType(type).price(price).quantity(quantity).accountId(7).firmId(3)
                    .clOrdId(clOrdId);
            long number = sequence++;
            SpikeCluster.await(() -> client.send(command, bytes, bytes.length, number) > 0, TIMEOUT, client::poll,
                    "room");
            assertThat(was.done()).as("the script replaces an order with no fill").isZero();
            open.put(orderId, new Expected(was.sender(), clOrdId, bytes, quantity, 0, false, true));
        }

        /// T-0543: the end of a suspended order by its client's cancel, with the cancel's `ClOrdID`:
        /// its record ends.
        void suspendedEnd(final long orderId, final String cancelClOrdId) {
            long number = sequence++;
            SpikeCluster.await(() -> client.sendSuspendedEnd(orderId, ClusterProtocol.END_CANCELLED, cancelClOrdId,
                    number) > 0, TIMEOUT, client::poll, "room");
            assertThat(open.remove(orderId).suspended()).isTrue();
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
            others.forEach(ClusterCommandClient::close);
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

    /// T-0543: settings with a gateway endpoint, and a hold that no report of the test outlasts.
    private static ReplicaSettings settings(final Path dir, final Shard zero, final Shard one, final int replay,
            final int checkpoint, final String gatewayEndpoint) {
        ReplicaSettings plain = settings(dir, zero, one, replay, checkpoint, List.of());
        return new ReplicaSettings(plain.directory(), plain.shards(), plain.checkpointInterval(),
                plain.logReadInterval(), plain.checkpointHistory(), plain.aeronDirectory(), plain.replayEndpoint(),
                plain.archiveResponseEndpoint(), plain.egressEndpoint(), plain.checkpointEndpoint(), plain.peers(),
                plain.readinessFile(), new ReplicaSettings.ReadBack(Duration.ofMinutes(10), Duration.ofMinutes(10),
                        gatewayEndpoint));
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
                        shard.cluster.replayChannel(member), 4390 + member,
                                MatchingEventReader.SHORTEST_BODY)).append(' ');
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

    /// T-0543: what a replica holds of a session in a shard, read on its applying thread.
    private static String session(final Replica replica, final int shard, final String sender) {
        StringBuilder out = new StringBuilder();
        assertThat(replica.inspect(records -> {
            ReadBackState.Session session = records.readBack().session(shard, sender);
            out.append(session == null ? "none" : (session.loggedOn() ? "on" : "off") + " producer "
                    + session.producerId() + " epoch " + session.producerEpoch() + " since "
                    + session.sinceRecord());
        }, TIMEOUT.toNanos())).isTrue();
        return out.toString();
    }

    /// T-0543: asks a replica for a gateway's state until the replica is at the fences.
    private static State stateAsOf(final ReadBackClient client, final List<RecordId> fences, final Shard zero,
            final Shard one, final long[] asked) {
        List<Answer<State>> answers = new ArrayList<>();
        SpikeCluster.await(() -> {
            asked[0]++;
            Answer<State> answer = client.state(GATEWAY, fences, TIMEOUT.toNanos());
            assertThat(answer.status()).isIn(Status.OK, Status.NOT_AT_FENCE);
            answers.add(answer);
            return answer.status() == Status.OK;
        }, TIMEOUT, () -> {
            zero.client.poll();
            one.client.poll();
        }, "the replica to be at the gateway's fences");
        return answers.get(answers.size() - 1).value();
    }

    /// T-0543: the orders of an answer, as the test's `Expected`.
    private static List<String> orders(final State state) {
        List<String> orders = new ArrayList<>();
        for (final ReadBackProtocol.Order order : state.orders()) {
            ReadBackState.After now = order.now();
            orders.add(order.shard() + ": " + new Expected(order.senderCompId(), now.clOrdId(), now.block(),
                    now.openQuantity(), now.doneQuantity(), order.suspended(), !now.previousClOrdId().isEmpty()));
        }
        return orders;
    }

    /// T-0543: what the script leaves open of the shards' own gateway.
    private static List<String> expectedOfTheGateway(final Shard zero, final Shard one) {
        List<String> expected = new ArrayList<>();
        zero.open.forEach((orderId, order) -> {
            if (!zero.ofOthers.contains(orderId)) {
                expected.add("0: " + order);
            }
        });
        one.open.forEach((orderId, order) -> {
            if (!one.ofOthers.contains(orderId)) {
                expected.add("1: " + order);
            }
        });
        return expected;
    }

    /// T-0543: the first part of the read-back script: sessions, orders, a replace with its block,
    /// cancels, suspended orders with an end, and an order of another gateway.
    private static void gatewayScript(final Shard zero, final Shard one) {
        int limit = OrderType.LIMIT.wireValue();
        zero.logon(1, "S1");
        zero.logon(2, "S2");
        one.logon(1, "S1");
        zero.order(100, 1, "S1", "A", 1, BUY, 1_000, 100, limit);
        zero.order(101, 2, "S2", "B", 1, SELL, 1_000, 30, limit);
        zero.filled(100, 30);
        zero.filled(101, 30);
        zero.order(103, 1, "S1", "D", 1, BUY, 990, 50, limit);
        zero.replaceWithBlock(103, 1, 1, BUY, 980, 40, "D2");
        zero.order(105, 1, "S1", "E", 1, SELL, 1_060, 10, limit);
        zero.cancel(105, 1);
        zero.suspended(107, "S1", "G", 25);
        zero.suspended(108, "S1", "G2", 25);
        zero.suspendedEnd(108, "XG2");
        zero.logoff(2, "S2");
        zero.as(OTHER_GATEWAY, () -> {
            zero.logon(1, "S8");
            zero.order(120, 1, "S8", "Z", 2, BUY, 900, 5, limit);
        });
        one.order(100, 1, "S1", "N", 3, BUY, 1_000, 5, limit);
        one.order(200, 2, "S2", "O", 3, SELL, 1_000, 2, limit);
        one.filled(100, 2);
        one.filled(200, 2);
    }

    @Test
    @DisplayName("two replicas that read two shards at different paces hold, at equal places, checkpoints that "
            + "are equal byte for byte, with sessions, a replace's block, cancels, a suspended order's end and a "
            + "fence in them; the fenced gateway's sessions are logged off in both, and its successor reads the "
            + "old gateway's open orders back as of its fence, and a session's tail")
    void aGatewayReadsItsStateBack() throws IOException {
        Path dir = SpikeCluster.workDir("replicas-read-back");
        org.agrona.IoUtil.delete(dir.toFile(), true);
        int limit = OrderType.LIMIT.wireValue();
        long[] asked = {0};
        try (Shard zero = new Shard("read-back-shard-0", new int[] {1, 2}, 0, GATEWAY);
                Shard one = new Shard("read-back-shard-1", new int[] {3}, 1, GATEWAY);
                Aeron aeron = Aeron.connect(new Aeron.Context()
                        .aeronDirectoryName(zero.cluster.clientAeronDirectory()))) {
            String firstEndpoint = SpikeCluster.host() + ":" + one.cluster.sparePort(0);
            String secondEndpoint = SpikeCluster.host() + ":" + one.cluster.sparePort(1);
            Runnable work = () -> {
                zero.client.poll();
                one.client.poll();
            };
            // The first replica reads while the gateways send.
            Replica first = new Replica(settings(dir.resolve("a"), zero, one, 0, 2, firstEndpoint));
            first.start();
            Replica second = null;
            try (ReadBackClient client = new ReadBackClient(aeron, firstEndpoint, SpikeCluster.host())) {
                gatewayScript(zero, one);
                assertThat(held(first, zero, one)).containsExactlyElementsOf(expected(zero, one));
                RecordId oldFenceZero = zero.fence();
                RecordId oldFenceOne = one.fence();
                int oldEpochZero = zero.client.epoch();
                Place beforeTheFenceZero = first.place(0);
                Place beforeTheFenceOne = first.place(1);
                assertThat(session(first, 0, "S1")).startsWith("on producer " + GATEWAY + " epoch " + oldEpochZero);
                assertThat(session(first, 0, "S2")).startsWith("off producer " + GATEWAY);
                asked[0]++;
                assertThat(client.state(GATEWAY, List.of(oldFenceZero, oldFenceOne), TIMEOUT.toNanos()).status())
                        .as("the first gateway's own fences are its latest").isEqualTo(Status.OK);

                // The second replica starts when all of that is recorded: it reads at another pace.
                second = new Replica(settings(dir.resolve("b"), zero, one, 1, 3, secondEndpoint));
                second.start();

                // A second process of the gateway opens its epoch in each shard: the fences.
                List<String> openAtTheFence = expectedOfTheGateway(zero, one);
                zero.takeOver();
                one.takeOver();
                List<RecordId> fences = List.of(zero.fence(), one.fence());
                assertThat(fences.get(0).recordNumber()).isGreaterThan(beforeTheFenceZero.recordNumber());

                State state = stateAsOf(client, fences, zero, one, asked);
                assertThat(orders(state)).as("the old gateway's open orders, and none of gateway " + OTHER_GATEWAY)
                        .containsExactlyElementsOf(openAtTheFence).hasSize(4);
                assertThat(state.orders()).extracting(ReadBackProtocol.Order::orderId).doesNotContain(120L);
                assertThat(state.highestCount()).as("the highest order id that the gateway sent").isEqualTo(200);
                assertThat(state.used()).extracting(used -> used.shard() + "/" + used.senderCompId() + "/"
                        + used.clOrdId() + "/" + used.closed()).contains("0/S1/A/false", "0/S1/D/false",
                        "0/S1/D2/false", "0/S1/E/true", "0/S1/X-105/true", "0/S1/G/false", "0/S1/G2/true",
                        "0/S1/XG2/true",
                        "0/S2/B/true", "1/S1/N/false", "1/S2/O/true").doesNotContain("0/S8/Z/false");
                assertThat(state.heading().places().get(0).recordNumber())
                        .isGreaterThanOrEqualTo(fences.get(0).recordNumber());
                assertThat(state.heading().incomplete()).isFalse();
                assertThat(state.heading().clOrdIdRetentionNanos()).isEqualTo(Duration.ofMinutes(10).toNanos());
                asked[0]++;
                assertThat(client.state(GATEWAY, List.of(oldFenceZero, oldFenceOne), TIMEOUT.toNanos()).status())
                        .as("the old gateway's fences are not the latest any more").isEqualTo(Status.NOT_AT_FENCE);
                asked[0]++;
                assertThat(client.state(GATEWAY, List.of(fences.get(0), oldFenceOne), TIMEOUT.toNanos()).status())
                        .isEqualTo(Status.NOT_AT_FENCE);

                // The fence logged the gateway's sessions off, and no other gateway's.
                assertThat(session(first, 0, "S1")).isEqualTo("off producer " + GATEWAY + " epoch " + oldEpochZero
                        + " since " + fences.get(0).recordNumber());
                assertThat(session(first, 1, "S1")).endsWith(" since " + fences.get(1).recordNumber())
                        .startsWith("off ");
                assertThat(session(first, 0, "S8")).startsWith("on producer " + OTHER_GATEWAY);

                // S1's tail as of the places before the fence, and as of the fence.
                asked[0]++;
                Answer<List<TailReport>> tail = client.tail("S1", List.of(fences.get(0), fences.get(1)),
                        TIMEOUT.toNanos());
                assertThat(tail.status()).isEqualTo(Status.OK);
                List<TailReport> reports = tail.value();
                assertThat(reports).extracting(TailReport::shard).isSorted().contains(0, 1);
                assertThat(reports.stream().filter(report -> report.shard() == 0)
                        .map(report -> report.report().recordNumber()).toList()).isSorted().doesNotHaveDuplicates()
                        .allMatch(number -> number < fences.get(0).recordNumber());
                ReadBackState.After afterFirst = reports.get(0).report().after();
                assertThat(afterFirst.clOrdId()).as("the acknowledgement of S1's first order").isEqualTo("A");
                assertThat(afterFirst.openQuantity()).isEqualTo(100);
                assertThat(reports).extracting(report -> report.shard() + "/" + report.report().after().clOrdId()
                        + "/" + report.report().after().previousClOrdId() + "/"
                        + report.report().after().openQuantity()).contains("0/A//70", "0/D//50", "0/D2/D/40",
                        "0/E//10", "1/N//5", "1/N//3");
                asked[0]++;
                long through = reports.get(0).report().recordNumber() + 2;
                Answer<List<TailReport>> earlier = client.tail("S1", List.of(new RecordId(
                        beforeTheFenceZero.incarnation(), through), RecordId.NONE), TIMEOUT.toNanos());
                assertThat(earlier.status()).isEqualTo(Status.OK);
                assertThat(earlier.value()).as("up to the asker's place, and nothing of a shard that it has not read")
                        .isNotEmpty().hasSizeLessThan(reports.size())
                        .allMatch(report -> report.shard() == 0 && report.report().recordNumber() <= through);
                asked[0]++;
                assertThat(client.tail("S1", List.of(new RecordId(fences.get(0).incarnation(),
                        fences.get(0).recordNumber() + 1_000), RecordId.NONE), TIMEOUT.toNanos()).status())
                        .isEqualTo(Status.BEHIND);
                assertThat(beforeTheFenceOne).isNotNull();

                // The successor goes on: a session logs on again, and an order rests.
                one.logon(1, "S1");
                zero.order(130, 1, "S1", "R", 1, BUY, 960, 7, limit);
                assertThat(held(first, zero, one)).containsExactlyElementsOf(expected(zero, one));
                assertThat(held(second, zero, one)).containsExactlyElementsOf(expected(zero, one));
                assertThat(session(first, 1, "S1")).startsWith("on producer " + GATEWAY + " epoch "
                        + one.client.epoch());
                asked[0]++;
                Answer<State> later = client.state(GATEWAY, fences, TIMEOUT.toNanos());
                assertThat(later.status()).as("the fences are still the gateway's latest").isEqualTo(Status.OK);
                assertThat(orders(later.value())).containsExactlyElementsOf(expectedOfTheGateway(zero, one))
                        .hasSize(5);
                asked[0]++;
                Answer<Heading> heading = client.heading(TIMEOUT.toNanos());
                assertThat(heading.status()).isEqualTo(Status.OK);
                assertThat(heading.value().places()).containsExactly(
                        new RecordId(first.place(0).incarnation(), first.place(0).recordNumber()),
                        new RecordId(first.place(1).incarnation(), first.place(1).recordNumber()));
                assertThat(heading.value().reportHoldNanos()).isEqualTo(Duration.ofMinutes(10).toNanos());
                // The heading's places are in the replica's own history: a tail as of them is answered.
                asked[0]++;
                Answer<List<TailReport>> asOfTheHeading = client.tail("S1", heading.value().places(),
                        TIMEOUT.toNanos());
                assertThat(asOfTheHeading.status()).isEqualTo(Status.OK);
                assertThat(asOfTheHeading.value()).hasSizeGreaterThan(reports.size());

                // A cancel's own ClOrdID, from its command or from a suspended order's end, is used and
                // closed on both replicas.
                for (final Replica replica : new Replica[] {first, second}) {
                    List<String> cancels = new ArrayList<>();
                    assertThat(replica.inspect(records -> {
                        for (final ReadBackState.UsedKey key : new ReadBackState.UsedKey[] {
                            new ReadBackState.UsedKey("S1", "X-105", 0, 105),
                            new ReadBackState.UsedKey("S1", "XG2", 0, 108)}) {
                            ReadBackState.Used used = records.readBack().used().get(key);
                            cancels.add(key.clOrdId() + (used == null ? " not kept" : " producer " + used.producerId()
                                    + " closed " + used.closed() + " at " + (used.closedAt() > 0 ? "a time" : "0")));
                        }
                    }, TIMEOUT.toNanos())).isTrue();
                    assertThat(cancels).containsExactly("X-105 producer " + GATEWAY + " closed true at a time",
                            "XG2 producer " + GATEWAY + " closed true at a time");
                }
                // The second replica holds the same, and answers the same.
                for (final String sender : new String[] {"S1", "S2", "S8"}) {
                    assertThat(session(second, 0, sender)).as(sender).isEqualTo(session(first, 0, sender));
                    assertThat(session(second, 1, sender)).as(sender).isEqualTo(session(first, 1, sender));
                }
                try (ReadBackClient other = new ReadBackClient(aeron, secondEndpoint, SpikeCluster.host())) {
                    Answer<State> same = other.state(GATEWAY, fences, TIMEOUT.toNanos());
                    assertThat(same.status()).isEqualTo(Status.OK);
                    assertThat(orders(same.value())).containsExactlyElementsOf(orders(later.value()));
                    assertThat(same.value().highestCount()).isEqualTo(later.value().highestCount());
                }
                Replica other = second;
                first.checkpointNow();
                other.checkpointNow();
                SpikeCluster.await(() -> first.checkpoints() == 1 && other.checkpoints() == 1, TIMEOUT, work,
                        "both checkpoints");
                assertThat(first.place(0)).isEqualTo(other.place(0));
                assertThat(first.place(1)).isEqualTo(other.place(1));
                assertThat(Files.readAllBytes(other.store().newest())).as("equal places, equal bytes")
                        .isEqualTo(Files.readAllBytes(first.store().newest()));
                assertThat(first.usedClOrdIds()).isEqualTo(other.usedClOrdIds()).isGreaterThanOrEqualTo(12);
                assertThat(first.sessions()).isEqualTo(other.sessions()).isGreaterThanOrEqualTo(4);
                SpikeCluster.await(() -> first.gatewayRequests() == asked[0], TIMEOUT, work, "the replica to count "
                        + asked[0] + " requests of gateways; it counts " + first.gatewayRequests());
                assertThat(other.gatewayRequests()).isEqualTo(1);
                assertThat(first.stoppedBecause()).isNull();
                assertThat(other.stoppedBecause()).isNull();
            } finally {
                if (second != null) {
                    second.close();
                }
                first.close();
            }
        }
    }
}
