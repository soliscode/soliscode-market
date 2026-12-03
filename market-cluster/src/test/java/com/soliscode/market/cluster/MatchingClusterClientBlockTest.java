/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.Aeron;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.RecordingLog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0520 (ADR 041, "The client block in the log entry") — three members of a shard: new orders'
/// entries carry client blocks of every size, suspended orders are entries of their own, and a
/// reader of a member's output reads each record's block back from that member's log.
@Tag("cluster-spike")
class MatchingClusterClientBlockTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final long SUSPENDED_ORDERS_FROM = 5_000_000L;

    /// One record as a reader with blocks gives it.
    record Read(Place place, int recordKind, ClientBlockReader.Entry entry) {
    }

    /// What a test sent: each new order's block and each suspended order's, by order id, in order.
    static final class Sent {
        private final Map<Long, byte[]> orders = new LinkedHashMap<>();
        private final Map<Long, byte[]> suspended = new LinkedHashMap<>();
        private final ClientBlock block = new ClientBlock();
        private int count;
        private long nextSuspended = SUSPENDED_ORDERS_FROM;

        /// Sends a flow's commands: every new order with a block (small, with texts of 300 bytes, or
        /// of the longest length, in turn), and a suspended order after every fortieth command.
        void send(final ClusterCommandClient client, final SpikeWorkload.RandomFlow flow, final int commands,
                final Runnable work) {
            for (int i = 0; i < commands; i++) {
                MutableMatchingCommand command = flow.next();
                if (command.commandType() == CommandType.NEW_ORDER.wireValue()) {
                    byte[] bytes = encode(ClientBlock.TYPE_ORDER, command.orderId(), command.instrumentId(), count++);
                    orders.put(command.orderId(), bytes);
                    SpikeCluster.await(() -> client.send(command, bytes, bytes.length) > 0, TIMEOUT, work, "room");
                } else {
                    SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, work, "room");
                }
                if (i % 40 == 39) {
                    long orderId = nextSuspended++;
                    byte[] bytes = encode(ClientBlock.TYPE_SUSPENDED, orderId, 1, count++);
                    suspended.put(orderId, bytes);
                    SpikeCluster.await(() -> client.sendSuspended(bytes, bytes.length) > 0, TIMEOUT, work, "room");
                }
                work.run();
            }
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the acknowledgements");
        }

        private byte[] encode(final int type, final long orderId, final int instrumentId, final int size) {
            String clOrdId = switch (size % 3) {
                case 0 -> "CL-" + orderId;
                case 1 -> ("CL-" + orderId + "-").repeat(100).substring(0, 300);
                default -> "L".repeat(ClientBlock.MAX_LENGTH - ClientBlock.MIN_LENGTH - 300 - 6 - 3);
            };
            String account = size % 3 == 0 ? "ACC-7" : "A".repeat(300);
            OrderContext order = new OrderContext(orderId, clOrdId, instrumentId, 1, 0, 2, 0, 1_000L, 10L, 0L, 0L, 7, 3,
                    0L, 1_700_000_000_000_000_000L + orderId, null, 0L, (byte) 0, 0, 0L, 0b10010);
            assertThat(block.encode(type, order, account, "SENDER", "6 S")).isTrue();
            if (size % 3 == 2) {
                assertThat(block.length()).as("the longest block").isEqualTo(ClientBlock.MAX_LENGTH);
            }
            return Arrays.copyOf(block.bytes(), block.length());
        }
    }

    @Test
    @DisplayName("blocks of every size go through the log, past a filled gap, and are read back whole with the output")
    void blocksAreReadBackWithTheOutput() {
        // A ring of 256 records and a recording stream of 64 KiB: a recorder that stalls is overrun at once.
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("client-block"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 8, 64 * 1024)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, 1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(41, 4);
            Sent sent = new Sent();
            sent.send(client, flow, 600, work);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, leader, cluster.service(leader).eventNumber(),
                    work);

            // A gap on the leader: its records, of entries longer than the MTU too, are made again from
            // the log by the filler, which compares the record at the recording's end, position included.
            OutputRecorder recorder = cluster.member(leader).recorder();
            long fillsBefore = recorder.fills();
            try (Aeron local = Aeron.connect(new Aeron.Context()
                    .aeronDirectoryName(cluster.memberAeronDirectory(leader)));
                    Subscription stuck = local.addSubscription("aeron:ipc", OutputRecording.STREAM_ID)) {
                SpikeCluster.await(stuck::isConnected, TIMEOUT, work, "the stuck subscriber");
                sent.send(client, flow, 1_200, work);
                SpikeCluster.await(() -> recorder.state() == OutputRecorder.FILLING, TIMEOUT, work,
                        "the service to give the recording up");
            }
            sent.send(client, flow, 400, work);
            long records = cluster.service(leader).eventNumber();
            for (int member = 0; member < 3; member++) {
                MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, records, work);
            }
            assertThat(recorder.fills()).as("the leader's gap was filled").isGreaterThan(fillsBefore);
            assertThat(cluster.service(leader).malformedRequests()).isZero();

            List<Read> first = null;
            for (int member = 0; member < 3; member++) {
                List<Read> reads = read(cluster, member, null, records, work);
                assertThat(reads).as("member %d: every record", member).hasSize((int) records);
                assertBlocks(reads, sent);
                if (first == null) {
                    first = reads;
                } else {
                    assertSame(reads, first, 0);
                }
            }

            // A consumer that resumes after the first of an entry's records gets the entry's block with
            // the next one, and one that resumes anywhere reads on with the same blocks.
            int inside = insideAnEntry(first);
            List<Read> resumed = read(cluster, (leader + 1) % 3, first.get(inside).place(), records, work);
            assertThat(resumed.get(0).place().logPosition()).as("the same entry's next record")
                    .isEqualTo(first.get(inside).place().logPosition());
            assertThat(resumed.get(0).entry().block()).isNotNull();
            assertSame(resumed, first, inside + 1);
            assertSame(read(cluster, leader, first.get(first.size() / 2).place(), records, work), first,
                    first.size() / 2 + 1);
            client.close();
        }
    }

    @Test
    @DisplayName("a block of a version that the reader does not know stops it, and the message names the entry")
    void aBlockOfAnotherVersionStopsTheReaderWhichNamesTheEntry() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("client-block-version"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            Map<Long, Long> commandOf = new HashMap<>();
            ClusterCommandClient client = cluster.client(1, 1, (request, outcome, command) -> {
                assertThat(outcome).as("the service takes a block of any version: it reads none")
                        .isEqualTo(ClusterProtocol.APPLIED);
                commandOf.put(request, command);
            });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(43, 4);
            Sent sent = new Sent();
            sent.send(client, flow, 60, work);
            MutableMatchingCommand order = new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue())
                    .sessionId(1).instrumentId(1).orderId(9_000_001L).side(0).orderType(2).price(900L).quantity(1)
                    .accountId(1).firmId(1).clOrdId("");
            byte[] newer = sent.encode(ClientBlock.TYPE_ORDER, 9_000_001L, 1, 0);
            newer[0] = 2; // a block of version 2
            long[] request = new long[1];
            SpikeCluster.await(() -> {
                request[0] = client.send(order, newer, newer.length);
                return request[0] > 0;
            }, TIMEOUT, work, "room");
            sent.send(client, flow, 60, work);
            long records = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, 0, records, work);
            long command = commandOf.get(request[0]);

            List<byte[]> plain = MatchingClusterOutputRecordingTest.read(cluster, 0, null, records, work);
            Place refused = null;
            Place lastOfEntry = null;
            long firstIncarnation = cluster.service(0).rootIncarnation();
            for (final byte[] record : plain) {
                Place place = Place.of(firstIncarnation, new UnsafeBuffer(record), 0);
                if (place.commandNumber() == command) {
                    refused = refused == null ? place : refused;
                    lastOfEntry = place;
                }
            }
            assertThat(refused).as("the order's first record").isNotNull();
            Place named = refused;

            List<Read> before = new ArrayList<>();
            assertThatThrownBy(() -> readInto(cluster, 0, null, records, work, before))
                    .isInstanceOfSatisfying(ClientBlockException.class,
                            e -> assertThat(e.reason()).isEqualTo(ClientBlockException.Reason.UNKNOWN_VERSION))
                    .hasMessageContaining("shard " + named.shard())
                    .hasMessageContaining("log position " + named.logPosition())
                    .hasMessageContaining("record " + named.recordNumber())
                    .hasMessageContaining("incarnation " + Long.toHexString(named.incarnation()))
                    .hasMessageContaining("command " + command)
                    .hasMessageContaining("version 2");
            assertThat(before).as("every record before it was delivered, and none of the refused entry")
                    .hasSize((int) named.recordNumber() - 1);
            assertThat(before.get(before.size() - 1).place().recordNumber()).isEqualTo(named.recordNumber() - 1);
            assertThat(before.get(0).place().recordNumber()).isEqualTo(1L);

            // A consumer that resumes just before the refused entry is refused at its first record,
            // and keeps the place that it started after.
            OutputRecordingScan.Place justBefore = before.get(before.size() - 1).place();
            try (AeronArchive archive = cluster.archive(0);
                    OutputRecordingReader reader = OutputRecordingReader.openWithBlocks(archive,
                            cluster.replayChannel(0), 4326, 4336, logRecording(cluster, 0), justBefore,
                            (place, buffer, offset, length, entry) -> {
                                throw new AssertionError("record " + place.recordNumber() + " was delivered");
                            })) {
                assertThat(reader.lastDelivered()).isEqualTo(justBefore);
                assertThatThrownBy(() -> SpikeCluster.await(() -> {
                    reader.poll();
                    return false;
                }, TIMEOUT, work, "the refusal")).isInstanceOf(ClientBlockException.class);
                assertThat(reader.lastDelivered()).as("nothing delivered: the place it was started after")
                        .isEqualTo(justBefore);
            }

            List<Read> after = read(cluster, 0, lastOfEntry, records, work);
            assertThat(after).as("a consumer started after the entry reads on").isNotEmpty();
            assertBlocksKnown(after, sent);
            client.close();
        }
    }

    @Test
    @DisplayName("the outbox holds entries of every length: a full ring waits, and a new leader gets them in order")
    void theOutboxHoldsEntriesOfEveryLength() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("client-block-outbox"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            // An outbox of 16 requests: a ring of 8,192 bytes, which four of the longest entries fill.
            ClusterCommandClient client = ClusterCommandClient.connect(cluster.clientAeronDirectory(),
                    cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0", 1, 1, 16,
                    Duration.ofMillis(2_000).toNanos(), (request, outcome, command) -> assertThat(outcome)
                            .as("each request applied once, in order").isEqualTo(ClusterProtocol.APPLIED));
            Runnable work = client::poll;
            SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, work, "the shard's incarnation");
            Sent sent = new Sent();
            List<Long> order = new ArrayList<>();
            long orderId = 7_000_000L;
            for (int i = 0; i < 4; i++) {
                byte[] longest = sent.encode(ClientBlock.TYPE_ORDER, orderId, 1, 2);
                sent.orders.put(orderId, longest);
                assertThat(client.send(resting(orderId), longest, longest.length)).as("entry %d fits", i).isPositive();
                order.add(orderId++);
            }
            byte[] fifth = sent.encode(ClientBlock.TYPE_ORDER, orderId, 1, 0);
            assertThat(client.send(resting(orderId), fifth, fifth.length))
                    .as("the ring's bytes are taken, though it holds 4 requests of 16").isEqualTo(-1L);
            assertThat(client.unacknowledged()).isEqualTo(4L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the acknowledgements");

            // Entries of every length, round and round the ring, and the leader stopped part-way: the
            // requests not yet acknowledged are sent again from the ring to the new leader.
            for (int i = 0; i < 300; i++) {
                long id = orderId++;
                byte[] bytes = sent.encode(ClientBlock.TYPE_ORDER, id, 1 + i % 4, i);
                sent.orders.put(id, bytes);
                MutableMatchingCommand command = resting(id).instrumentId(1 + i % 4);
                SpikeCluster.await(() -> client.send(command, bytes, bytes.length) > 0, TIMEOUT, work, "room");
                order.add(id);
                if (i == 150) {
                    cluster.stop(leader);
                }
                if (i % 50 == 49) {
                    long suspendedId = SUSPENDED_ORDERS_FROM + i;
                    byte[] suspended = sent.encode(ClientBlock.TYPE_SUSPENDED, suspendedId, 1, i);
                    sent.suspended.put(suspendedId, suspended);
                    SpikeCluster.await(() -> client.sendSuspended(suspended, suspended.length) > 0, TIMEOUT, work,
                            "room");
                }
            }
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the acknowledgements");
            assertThat(client.resends()).as("the new leader was sent the outbox again").isPositive();
            int now = cluster.awaitLeader(TIMEOUT);
            assertThat(now).isNotEqualTo(leader);

            // The recording ends with a suspended order's record; a member stopped there starts again,
            // extends its recording, and has the same records as the others.
            int follower = cluster.running().stream().filter(i -> i != now).findFirst().orElseThrow();
            long records = cluster.service(now).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, follower, records, work);
            cluster.restart(leader); // the shard keeps its majority while the follower is down
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, leader, records, work);
            cluster.stop(follower);
            byte[] more = sent.encode(ClientBlock.TYPE_ORDER, orderId, 1, 1);
            sent.orders.put(orderId, more);
            MutableMatchingCommand last = resting(orderId);
            SpikeCluster.await(() -> client.send(last, more, more.length) > 0, TIMEOUT, work, "room");
            order.add(orderId);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the acknowledgement");
            cluster.restart(follower);
            long all = cluster.service(now).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, follower, all, work);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, now, all, work);

            List<Read> reads = read(cluster, follower, null, all, work);
            assertThat(reads).hasSize((int) all);
            assertThat(reads.get((int) records - 1).recordKind()).as("where the member stopped")
                    .isEqualTo(ClusterProtocol.OUT_SUSPENDED);
            assertBlocksKnown(reads, sent);
            List<Long> seen = new ArrayList<>();
            long position = 0L;
            for (final Read read : reads) {
                ClientBlock.Order block = read.entry().block();
                if (block != null && block.type() == ClientBlock.TYPE_ORDER && read.place().logPosition() != position) {
                    seen.add(block.order().orderId());
                }
                position = read.place().logPosition();
            }
            assertThat(seen).as("every order's entry once, in the order sent").isEqualTo(order);
            assertThat(reads.stream().filter(read -> read.recordKind() == ClusterProtocol.OUT_SUSPENDED).count())
                    .isEqualTo(sent.suspended.size());
            assertSame(read(cluster, now, null, all, work), reads, 0);
            client.close();
        }
    }

    @Test
    @DisplayName("a command held while its instrument cuts over is held with its block, and a suspended order in order")
    void aHeldCommandKeepsItsBlock() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("client-block-held"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            try (ShardedClusterTransport venue = new ShardedClusterTransport(new ClusterSessionTransport[] {
                ClusterSessionTransport.connect(cluster.clientAeron(), cluster.clientAeronDirectory(),
                        cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0", cluster.outputChannel(),
                        ClusterProtocol.OUTPUT_STREAM_ID, 1, 1, Duration.ofMillis(2_000).toNanos(), 0)},
                    new int[] {0, 0, 0, 0, 0})) {
                Runnable work = () -> {
                    while (venue.poll() != null) {
                        Thread.onSpinWait();
                    }
                };
                Sent sent = new Sent();
                ClientBlock block = new ClientBlock();
                List<Long> order = new ArrayList<>();
                UnsafeBuffer fence = new UnsafeBuffer(new byte[4]);
                fence.putInt(0, 2);
                // The instrument's commands are held, as from a cut-over's fence (which the shard
                // refuses here: nothing is being copied).
                venue.holdAndSend(2, ClusterProtocol.MIGRATE_FENCE, fence, 0, 4);
                for (int i = 0; i < 6; i++) {
                    long id = 8_000_000L + i;
                    boolean suspended = i % 3 == 2;
                    byte[] bytes = sent.encode(suspended ? ClientBlock.TYPE_SUSPENDED : ClientBlock.TYPE_ORDER, id, 2,
                            i);
                    ClientBlock.Order decoded = ClientBlock.decode(bytes, 0, bytes.length);
                    assertThat(block.encode(decoded.type(), decoded.order(), decoded.account(),
                            decoded.senderCompId(), decoded.execInstText())).isTrue();
                    if (suspended) {
                        sent.suspended.put(id, bytes);
                        assertThat(venue.sendSuspended(2, block)).isTrue();
                    } else {
                        sent.orders.put(id, bytes);
                        assertThat(venue.send(resting(id).instrumentId(2), block)).isTrue();
                    }
                    order.add(id);
                }
                // A command with no block is held in the same queue: the first order's cancel.
                assertThat(venue.send(new MutableMatchingCommand().commandType(CommandType.CANCEL.wireValue())
                        .sessionId(1).instrumentId(2).orderId(8_000_000L).clOrdId(""))).isTrue();
                work.run();
                long before = cluster.service(leader).eventNumber();
                venue.releaseInPlace(2);
                SpikeCluster.await(() -> cluster.service(leader).eventNumber() >= before + 7, TIMEOUT, work,
                        "the held requests applied");
                SpikeCluster.await(() -> venue.shard(0).unacknowledged() == 0, TIMEOUT, work, "their acknowledgements");
                long records = cluster.service(leader).eventNumber();
                MatchingClusterOutputRecordingTest.awaitRecorded(cluster, leader, records, work);

                List<Read> reads = read(cluster, leader, null, records, work);
                assertBlocksKnown(reads, sent);
                List<Long> seen = new ArrayList<>();
                long position = 0L;
                for (final Read read : reads) {
                    ClientBlock.Order held = read.entry().block();
                    if (held != null && read.place().logPosition() != position) {
                        seen.add(held.order().orderId());
                    }
                    position = read.place().logPosition();
                }
                assertThat(seen).as("the held orders and suspended orders, each with its block, in order")
                        .isEqualTo(order);
            }
        }
    }

    @Test
    @DisplayName("the leader's service thread allocates nothing for an order with a block, or a suspended order")
    void theServiceThreadAllocatesNothingForABlock() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("client-block-allocation"), 3,
                new SpikeVenue(new int[] {1}, 1 << 16, 0), "backoff", 2_000, 1 << 14)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, 1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            Sent sent = new Sent();
            byte[][] blocks = {sent.encode(ClientBlock.TYPE_ORDER, 1L, 1, 0),
                sent.encode(ClientBlock.TYPE_ORDER, 2L, 1, 1), sent.encode(ClientBlock.TYPE_ORDER, 3L, 1, 2)};
            byte[] suspended = sent.encode(ClientBlock.TYPE_SUSPENDED, 4L, 1, 1);
            MutableMatchingCommand command = new MutableMatchingCommand();
            long[] orderId = {9_500_000L};
            IntConsumer run = count -> {
                for (int i = 0; i < count; i++) {
                    // Bids at ten warmed levels: they rest. A new level's queue grows as it fills, which
                    // is the book's own allocation, so the measured run stays at the warmed levels.
                    command.reset();
                    command.commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1).instrumentId(1)
                            .orderId(orderId[0]++).side(0).orderType(2).price(90 + i % 10).quantity(1).accountId(1)
                            .firmId(1).clOrdId("");
                    byte[] block = blocks[i % 3];
                    SpikeCluster.await(() -> client.send(command, block, block.length) > 0, TIMEOUT, work, "room");
                    if (i % 10 == 9) {
                        SpikeCluster.await(() -> client.sendSuspended(suspended, suspended.length) > 0, TIMEOUT,
                                work, "room");
                    }
                    work.run();
                }
                SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the acknowledgements");
            };
            run.accept(12_000); // the warm-up
            com.sun.management.ThreadMXBean threads =
                    (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            long thread = cluster.service(leader).serviceThreadId();
            long events = cluster.service(leader).eventNumber();
            long before = threads.getThreadAllocatedBytes(thread);
            run.accept(500);
            assertThat(threads.getThreadAllocatedBytes(thread) - before)
                    .as("bytes allocated by the leader's service thread for 500 orders with blocks of every size "
                            + "and 50 suspended orders").isZero();
            assertThat(cluster.service(leader).eventNumber() - events).as("each wrote its records")
                    .isGreaterThanOrEqualTo(550L);
            assertThat(cluster.awaitLeader(TIMEOUT)).as("the same leader was measured").isEqualTo(leader);
            client.close();
        }
    }

    private static MutableMatchingCommand resting(final long orderId) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(1).orderId(orderId).side(0).orderType(2).price(900L).quantity(1).accountId(1).firmId(1)
                .clOrdId("");
    }

    /// Every block that was sent is read back, byte for byte, with the records of its entry, and
    /// every suspended order has one record that says so.
    private static void assertBlocks(final List<Read> reads, final Sent sent) {
        Map<Long, Long> orderPositions = new HashMap<>();
        Map<Long, Long> suspendedPositions = new HashMap<>();
        boolean overMtu = false;
        ClientBlock again = new ClientBlock();
        for (final Read read : reads) {
            ClientBlock.Order block = read.entry().block();
            if (read.recordKind() == ClusterProtocol.OUT_SUSPENDED) {
                assertThat(read.entry().kind()).isEqualTo(ClusterProtocol.SUSPENDED);
                assertThat(block).isNotNull();
                assertThat(block.type()).isEqualTo(ClientBlock.TYPE_SUSPENDED);
                assertThat(suspendedPositions.put(block.order().orderId(), read.place().logPosition()))
                        .as("one record for a suspended order").isNull();
                assertThat(bytes(again, block)).isEqualTo(sent.suspended.get(block.order().orderId()));
            } else if (block != null) {
                assertThat(read.entry().kind()).isEqualTo(ClusterProtocol.COMMAND);
                assertThat(block.type()).isEqualTo(ClientBlock.TYPE_ORDER);
                byte[] bytes = bytes(again, block);
                assertThat(bytes).as("order %d's block", block.order().orderId())
                        .isEqualTo(sent.orders.get(block.order().orderId()));
                Long before = orderPositions.put(block.order().orderId(), read.place().logPosition());
                assertThat(before == null || before == read.place().logPosition())
                        .as("an order's block comes from one entry").isTrue();
                overMtu |= bytes.length == ClientBlock.MAX_LENGTH;
            }
            assertThat(read.entry().producerId()).isEqualTo(1);
            assertThat(read.entry().producerEpoch()).isEqualTo(1);
        }
        assertThat(orderPositions.keySet()).as("every new order's block").isEqualTo(sent.orders.keySet());
        assertThat(suspendedPositions.keySet()).as("every suspended order").isEqualTo(sent.suspended.keySet());
        assertThat(overMtu).as("an entry of 2,048 bytes, in two fragments of the log").isTrue();
    }

    static void assertBlocksKnown(final List<Read> reads, final Sent sent) {
        ClientBlock again = new ClientBlock();
        for (final Read read : reads) {
            ClientBlock.Order block = read.entry().block();
            if (block != null) {
                byte[] expected = block.type() == ClientBlock.TYPE_SUSPENDED
                        ? sent.suspended.get(block.order().orderId()) : sent.orders.get(block.order().orderId());
                assertThat(bytes(again, block)).isEqualTo(expected);
            }
        }
    }

    private static byte[] bytes(final ClientBlock again, final ClientBlock.Order block) {
        assertThat(again.encode(block.type(), block.order(), block.account(), block.senderCompId(),
                block.execInstText())).isTrue();
        return Arrays.copyOf(again.bytes(), again.length());
    }

    /// `reads` are `all` from an index on: the same places, kinds and blocks.
    private static void assertSame(final List<Read> reads, final List<Read> all, final int from) {
        assertThat(reads).hasSize(all.size() - from);
        for (int i = 0; i < reads.size(); i++) {
            Read one = reads.get(i);
            Read other = all.get(from + i);
            assertThat(one.place()).as("record %d", from + i + 1).isEqualTo(other.place());
            assertThat(one.recordKind()).isEqualTo(other.recordKind());
            assertThat(one.entry()).as("record %d's entry", from + i + 1).isEqualTo(other.entry());
        }
    }

    /// The index of a record that has a block and is followed by another record of the same entry.
    private static int insideAnEntry(final List<Read> reads) {
        for (int i = reads.size() / 3; i + 1 < reads.size(); i++) {
            if (reads.get(i).entry().block() != null
                    && reads.get(i).place().logPosition() == reads.get(i + 1).place().logPosition()) {
                return i;
            }
        }
        throw new AssertionError("no new order with two records");
    }

    /// Reads a member's recording with blocks, after a place, up to a record number.
    static List<Read> read(final SpikeCluster cluster, final int member, final Place after, final long through,
            final Runnable work) {
        List<Read> reads = new ArrayList<>();
        readInto(cluster, member, after, through, work, reads);
        return reads;
    }

    private static void readInto(final SpikeCluster cluster, final int member, final Place after, final long through,
            final Runnable work, final List<Read> reads) {
        long[] last = {after == null ? 0L : after.recordNumber()};
        try (AeronArchive archive = cluster.archive(member);
                OutputRecordingReader reader = OutputRecordingReader.openWithBlocks(archive,
                        cluster.replayChannel(member), 4320 + member, 4330 + member, logRecording(cluster, member),
                        after,
                        (place, buffer, offset, length, entry) -> {
                            reads.add(new Read(place, ClusterProtocol.kindOf(buffer.getInt(offset
                                    + ClusterProtocol.OUT_KIND_OFFSET)), entry));
                            last[0] = place.recordNumber();
                        })) {
            SpikeCluster.await(() -> {
                reader.poll();
                return last[0] >= through;
            }, TIMEOUT, work, "member " + member + "'s recording read with blocks up to record " + through);
        }
    }

    /// The recording of the shard's log in a member's archive.
    static long logRecording(final SpikeCluster cluster, final int member) {
        try (RecordingLog log = new RecordingLog(new File(cluster.member(member).spec().baseDir(), "cluster"),
                false)) {
            return log.findLastTermRecordingId();
        }
    }
}
