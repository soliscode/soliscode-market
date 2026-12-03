/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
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

import com.soliscode.market.aggregation.OrderRecord;
import com.soliscode.market.aggregation.Replica;
import com.soliscode.market.aggregation.ReplicaSettings;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055; acceptance boxes 2 and 4) — a shard whose members no longer keep the start of
/// their log. No procedure of the venue seeds a member, and a member never prunes log that its kept
/// output points into, so the test seeds every member by hand, as T-0520's prune test seeds one:
/// each loses its output recording and the first segments of its log, and records again from its
/// snapshot on.
///
/// A third replica, stopped early, shows the cases of a place that no follower holds any more: it
/// waits and is not ready, and its checkpoint, copied by a peer, is refused by the copy's trial.
///
/// The test is in this package, in `market-aggregation`'s tests, for the cluster fixtures that it
/// shares with `market-cluster`'s tests.
@Tag("integration")
class ReplicaSeededMembersTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(180);
    private static final int SEGMENT = 1024 * 1024;
    private static final long OLD_ORDER = 77L;
    private static final int QUIET_INSTRUMENT = 5;

    @Test
    @DisplayName("an order older than the kept log keeps its record through a restart of the replica that kept "
            + "its checkpoint; a replica with no checkpoint reads every block from the oldest kept record on, "
            + "is marked incomplete, and has no record of the old order")
    void anOrderOlderThanTheKeptLog() {
        Path dir = SpikeCluster.workDir("replica-seeded");
        org.agrona.IoUtil.delete(dir.toFile(), true);
        try (SpikeCluster cluster = new SpikeCluster(dir.resolve("shard"), 3, new SpikeVenue(QUIET_INSTRUMENT,
                1 << 12), "backoff", 2_000, 1 << 12, 64 * 1024, SEGMENT);
                ClusterCommandClient client = cluster.client(1, 1, (request, outcome, command) -> { })) {
            int leader = cluster.awaitLeader(TIMEOUT);
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(29, QUIET_INSTRUMENT - 1);
            MatchingClusterClientBlockTest.Sent sent = new MatchingClusterClientBlockTest.Sent();

            // The old order: good till cancelled, on an instrument that the flow never trades.
            byte[] oldBlock = sendOld(client, work);
            // A replica that is stopped early: its checkpoint's place will be behind every member.
            Replica early = new Replica(settings(dir.resolve("early"), cluster, 2, 3, List.of()));
            early.start();
            try {
                sent.send(client, flow, 200, work);
                awaitApplied(early, cluster, client);
                early.checkpointNow();
                SpikeCluster.await(() -> early.checkpoints() == 1, TIMEOUT, work, "the early checkpoint");
            } finally {
                early.close();
            }
            sent.send(client, flow, 6_000, work);
            long snapshot = MatchingClusterOutputPruneTest.snapshot(cluster, leader, work);
            assertThat(snapshot).as("the snapshot is past the log's first segments").isGreaterThan(3L * SEGMENT);
            sent.send(client, flow, 500, work);

            long oldEntry;
            Replica kept = new Replica(settings(dir.resolve("kept"), cluster, 0, -1, List.of()));
            kept.start();
            try {
                awaitApplied(kept, cluster, client);
                OrderRecord old = find(kept, "OLD").get(0);
                oldEntry = old.origin().logPosition();
                assertThat(old.block()).isEqualTo(oldBlock);
                kept.checkpointNow();
                SpikeCluster.await(() -> kept.checkpoints() == 1, TIMEOUT, work, "the checkpoint");
            } finally {
                kept.close();
            }

            // Every member loses its recording and the start of its log, one at a time.
            for (int member = 0; member < 3; member++) {
                File memberDir = cluster.member(member).spec().baseDir();
                cluster.stop(member);
                try (OfflineOutputRecording offline = new OfflineOutputRecording(memberDir)) {
                    assertThat(offline.seed(snapshot - 2L * SEGMENT)).isGreaterThan(oldEntry);
                }
                cluster.restart(member);
                cluster.awaitLeader(TIMEOUT);
                MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member,
                        cluster.service(cluster.awaitLeader(TIMEOUT)).eventNumber(), work);
            }
            sent.send(client, flow, 3_000, work);
            MatchingClusterOutputPruneTest.snapshot(cluster, cluster.awaitLeader(TIMEOUT), work);
            sent.send(client, flow, 500, work);
            for (int member = 0; member < 3; member++) {
                MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member,
                        cluster.service(cluster.awaitLeader(TIMEOUT)).eventNumber(), work);
                cluster.member(member).recorder().pruneNow(); // as far as the rules allow
                assertThat(MatchingClusterOutputPruneTest.logStart(cluster, member))
                        .as("member %d no longer keeps the old order's entry", member).isGreaterThan(oldEntry);
            }

            // The early replica's place is behind every follower's recording: it waits, is not ready,
            // and keeps its checkpoint. It still answers a peer.
            Replica behind = new Replica(settings(dir.resolve("early"), cluster, 2, 3, List.of()));
            behind.start();
            Replica again = new Replica(settings(dir.resolve("kept"), cluster, 0, -1, List.of()));
            // The replica with no checkpoint has the early one as its peer: it copies that checkpoint,
            // its trial finds that no follower holds the place, and the copy is thrown away.
            Replica cold = new Replica(settings(dir.resolve("cold"), cluster, 1, -1,
                    List.of(SpikeCluster.host() + ":" + cluster.sparePort(3))));
            again.start();
            cold.start();
            try {
                SpikeCluster.await(() -> behind.waitingFor() != null && behind.waitingFor().contains("after the place"),
                        TIMEOUT, work, "the early replica to wait: " + behind.waitingFor());
                assertThat(behind.ready()).isFalse();
                assertThat(behind.stoppedBecause()).as("it waits; it does not stop").isNull();
                assertThat(dir.resolve("early").resolve("ready")).doesNotExist();
                assertThat(behind.store().checkpoints()).as("it keeps its checkpoint").hasSize(1);
                awaitApplied(again, cluster, client);
                awaitApplied(cold, cluster, client);
                assertThat(again.stoppedBecause()).isNull();
                assertThat(cold.stoppedBecause()).as("every record from the oldest kept one on has its entry").isNull();

                // Box 4: the replica that kept its checkpoint still has the old order, as sent.
                assertThat(find(again, "OLD")).hasSize(1);
                assertThat(find(again, "OLD").get(0).block()).isEqualTo(oldBlock);
                // Box 2, and what is lost: the replica with no checkpoint started at the oldest kept
                // record, is marked incomplete from it, and does not have the old order.
                Map<Long, String> all = records(again);
                Map<Long, String> fromKept = records(cold);
                long[] incompleteFrom = new long[1];
                assertThat(cold.inspect(state -> incompleteFrom[0] = state.incomplete().getOrDefault(0, 0L),
                        TIMEOUT.toNanos())).isTrue();
                assertThat(incompleteFrom[0]).as("the first kept record").isGreaterThan(1L);
                assertThat(find(cold, "OLD")).isEmpty();
                assertThat(fromKept).isNotEmpty();
                assertThat(cold.store().checkpoints()).as("the copy that its trial refused was not kept").isEmpty();
                all.keySet().removeIf(first -> first < incompleteFrom[0]);
                assertThat(fromKept).as("every order whose entry is kept has the same record on both")
                        .isEqualTo(all);
                SpikeCluster.await(() -> again.ready() && cold.ready(), TIMEOUT, work, "both replicas ready");
                assertThat(dir.resolve("cold").resolve("ready")).content().startsWith("READY incomplete-from-shard-0");

                // The old order still trades: its fill ends the kept record.
                MutableMatchingCommand sell = new MutableMatchingCommand()
                        .commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1).instrumentId(QUIET_INSTRUMENT)
                        .orderId(OLD_ORDER + 1).side(1).orderType(OrderType.LIMIT.wireValue()).price(500L)
                        .quantity(10L).accountId(1).firmId(1).clOrdId("");
                byte[] sellBlock = block(OLD_ORDER + 1, "HIT", 1);
                SpikeCluster.await(() -> client.send(sell, sellBlock, sellBlock.length) > 0, TIMEOUT, work, "room");
                awaitApplied(again, cluster, client);
                awaitApplied(cold, cluster, client);
                assertThat(find(again, "OLD")).isEmpty();
                assertThat(find(again, "HIT")).isEmpty();
                assertThat(cold.stoppedBecause()).isNull();
            } finally {
                again.close();
                cold.close();
                behind.close();
            }
        }
    }

    private static byte[] block(final long orderId, final String clOrdId, final int side) {
        ClientBlock block = new ClientBlock();
        OrderContext order = new OrderContext(orderId, clOrdId, QUIET_INSTRUMENT, 1, side, OrderType.LIMIT.wireValue(),
                1, 500L, 10L, 0L, 0L, 7, 3, 0L, 1L, null, 0L, (byte) 0, 0, 0L, 0);
        assertThat(block.encode(ClientBlock.TYPE_ORDER, order, "OLD-ACCOUNT", "SENDER", null)).isTrue();
        return Arrays.copyOf(block.bytes(), block.length());
    }

    private static byte[] sendOld(final ClusterCommandClient client, final Runnable work) {
        byte[] bytes = block(OLD_ORDER, "OLD", 0);
        MutableMatchingCommand command = new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(1).instrumentId(QUIET_INSTRUMENT).orderId(OLD_ORDER).side(0)
                .orderType(OrderType.LIMIT.wireValue()).price(500L).quantity(10L).accountId(7).firmId(3).clOrdId("OLD");
        SpikeCluster.await(() -> client.send(command, bytes, bytes.length) > 0, TIMEOUT, work, "room");
        return bytes;
    }

    private static ReplicaSettings settings(final Path dir, final SpikeCluster cluster, final int port,
            final int checkpointPort, final List<String> peers) {
        return new ReplicaSettings(dir, List.of(new ShardSource(List.of(SpikeCluster.host(), SpikeCluster.host(),
                SpikeCluster.host()), cluster.basePort())), Duration.ofHours(1), Duration.ofMillis(20),
                Duration.ofHours(24), cluster.clientAeronDirectory(), SpikeCluster.host() + ":"
                + cluster.sparePort(port), SpikeCluster.host() + ":0", SpikeCluster.host() + ":0",
                checkpointPort < 0 ? null : SpikeCluster.host() + ":" + cluster.sparePort(checkpointPort), peers,
                dir.resolve("ready"));
    }

    private static void awaitApplied(final Replica replica, final SpikeCluster cluster,
            final ClusterCommandClient client) {
        SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the acknowledgements");
        long through = cluster.service(cluster.awaitLeader(TIMEOUT)).eventNumber();
        SpikeCluster.await(() -> {
            assertThat(replica.stoppedBecause()).as("the replica stopped").isNull();
            var place = replica.place(0);
            return place != null && place.recordNumber() >= through;
        }, TIMEOUT, client::poll, "the replica to apply record " + through + " (it waits for "
                + replica.waitingFor() + ")");
    }

    private static List<OrderRecord> find(final Replica replica, final String clOrdId) {
        List<OrderRecord> found = new ArrayList<>();
        assertThat(replica.inspect(state -> found.addAll(state.find("SENDER", clOrdId)), TIMEOUT.toNanos())).isTrue();
        return found;
    }

    /// Every record of a replica, by the number of its first output record.
    private static Map<Long, String> records(final Replica replica) {
        Map<Long, String> records = new TreeMap<>();
        assertThat(replica.inspect(state -> {
            for (final OrderRecord record : state.all()) {
                records.put(record.firstRecordNumber(), record.senderCompId() + "/" + record.clOrdId().length() + " "
                        + record.openQuantity() + "/" + record.doneQuantity() + " " + record.suspended() + " "
                        + record.replaced() + " " + Arrays.hashCode(record.block()));
            }
        }, TIMEOUT.toNanos())).isTrue();
        return records;
    }
}
