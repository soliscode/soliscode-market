/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.SpikeCluster;
import com.soliscode.market.cluster.SpikeVenue;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0599 (ADR 062, section 2) — the output follower reads every shard's output from a member's recording, from the
/// first record and on as the shard writes, without the log; a shard of three members is read from a follower.
@Tag("integration")
class OutputFollowerClusterTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);

    @Test
    @DisplayName("every shard's records are given in order from the first, and the follower says when it caught up")
    void everyShardsRecordsAreGivenInOrderFromTheFirst() {
        List<long[]> records = new CopyOnWriteArrayList<>();
        List<long[]> starts = new CopyOnWriteArrayList<>();
        try (SpikeCluster zero = shard("follower-a", 1, 0, 3); SpikeCluster one = shard("follower-b", 2, 1, 1);
                ClusterCommandClient a = zero.client(1, (request, outcome, command) -> { });
                ClusterCommandClient b = one.client(1, (request, outcome, command) -> { })) {
            order(a, 1, 1L);
            order(b, 2, 2L);
            SpikeCluster.await(() -> a.unacknowledged() == 0 && b.unacknowledged() == 0, TIMEOUT, () -> {
                a.poll();
                b.poll();
            }, "the orders applied");
            String host = SpikeCluster.host();
            OutputFollower.Settings settings = new OutputFollower.Settings(
                    List.of(ShardSource.ofIngressEndpoints(zero.ingressEndpoints()),
                            ShardSource.ofIngressEndpoints(one.ingressEndpoints())),
                    zero.clientAeronDirectory(), host + ":" + zero.sparePort(0), host + ":0", host + ":0");
            try (OutputFollower follower = new OutputFollower(settings, new OutputFollower.Handler() {
                @Override
                public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                        final int length) {
                    records.add(new long[] {shard, place.recordNumber()});
                }

                @Override
                public void startedAt(final int shard, final long firstRecordNumber) {
                    starts.add(new long[] {shard, firstRecordNumber});
                }
            }, "test-output-follower")) {
                follower.start();
                SpikeCluster.await(follower::caughtUp, TIMEOUT, () -> { }, "the follower caught up");
                int before = records.size();
                order(a, 1, 3L); // written after the follower caught up: followed as the shard writes it
                SpikeCluster.await(() -> records.size() > before, TIMEOUT, a::poll, "a record written since");

                assertThat(starts).extracting(start -> start[1]).as("both recordings start at the log's first record")
                        .containsOnly(1L);
                assertThat(follower.failure(0)).isNull();
                assertThat(follower.failure(1)).isNull();
                assertThat(follower.place(0)).isNotNull();
                assertThat(follower.place(1)).isNotNull();
                for (final int shard : new int[] {0, 1}) {
                    long[] numbers = records.stream().filter(r -> r[0] == shard).mapToLong(r -> r[1]).toArray();
                    assertThat(numbers).as("shard %d's records, each once, in order, from the first", shard)
                            .isNotEmpty().startsWith(1L).isSorted().doesNotHaveDuplicates();
                }
            }
        }
    }

    private static SpikeCluster shard(final String name, final int instrument, final int shard, final int members) {
        SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir(name), members,
                new SpikeVenue(new int[] {instrument}, 1 << 10, shard), "backoff", 2_000, 1 << 14);
        cluster.awaitLeader(TIMEOUT);
        return cluster;
    }

    private static void order(final ClusterCommandClient client, final int instrument, final long orderId) {
        MutableMatchingCommand order = new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(1).instrumentId(instrument).orderId(orderId).side(0)
                .orderType(OrderType.LIMIT.wireValue()).price(100L).quantity(10L)
                .timeInForce(TimeInForce.GTC.wireValue()).accountId(7).firmId(1).clOrdId("");
        SpikeCluster.await(() -> client.send(order) > 0, TIMEOUT, client::poll, "room");
    }
}
