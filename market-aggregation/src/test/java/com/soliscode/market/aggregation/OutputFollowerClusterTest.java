/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.nio.file.Path;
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

    @Test
    @DisplayName("T-0524: a follower driven by its owner's thread starts after the place saved for the shard's log; a "
            + "place of another log is not taken, and the reader starts at the first record")
    void aPolledFollowerStartsAfterTheSavedPlaceOfItsLog() {
        List<Place> given = new CopyOnWriteArrayList<>();
        try (SpikeCluster zero = shard("follower-polled", 1, 0, 3);
                ClusterCommandClient a = zero.client(1, (request, outcome, command) -> { })) {
            order(a, 1, 1L);
            order(a, 1, 2L);
            SpikeCluster.await(() -> a.unacknowledged() == 0, TIMEOUT, a::poll, "the orders applied");
            String host = SpikeCluster.host();
            Place[] saved = new Place[1];
            for (int run = 0; run < 3; run++) {
                OutputFollower.Settings settings = new OutputFollower.Settings(
                        List.of(ShardSource.ofIngressEndpoints(zero.ingressEndpoints())), zero.clientAeronDirectory(),
                        host + ":" + zero.sparePort(run), host + ":0", host + ":0");
                boolean otherLog = run == 2;
                int[] asked = {0};
                boolean failOnce = run == 1;
                OutputFollower.Rules rules = new OutputFollower.Rules((shard, firstIncarnation) -> {
                    if (failOnce && asked[0]++ == 0) {
                        // T-0524: the consumer's store fails once (a database outage): the reader waits, not stops
                        throw new IllegalArgumentException("the audit database is not reachable");
                    }
                    Place place = saved[0];
                    return place == null || (otherLog ? place.firstIncarnation() == firstIncarnation
                            : place.firstIncarnation() != firstIncarnation) ? null : place;
                }, true, OutputFollower.ForkList.parse(""));
                given.clear();
                try (OutputFollower follower = new OutputFollower(settings, rules, new OutputFollower.Handler() {
                    @Override
                    public void onRecord(final int shard, final Place place, final DirectBuffer buffer,
                            final int offset, final int length) {
                        given.add(place);
                    }

                    @Override
                    public void startedAt(final int shard, final long firstRecordNumber) {
                    }
                }, "unused")) {
                    follower.startPolled();
                    if (run == 1) {
                        order(a, 1, 3L); // written after the place
                    }
                    SpikeCluster.await(() -> {
                        follower.poll();
                        return follower.caughtUp() && !given.isEmpty();
                    }, TIMEOUT, a::poll, "the follower caught up");
                    assertThat(follower.failure(0)).isNull();
                }
                if (run == 0) {
                    assertThat(given.get(0).recordNumber()).as("no place: the first record").isEqualTo(1L);
                    saved[0] = given.get(given.size() - 1);
                } else if (run == 1) {
                    assertThat(given.get(0).recordNumber()).as("after the saved place")
                            .isEqualTo(saved[0].recordNumber() + 1);
                } else {
                    assertThat(given.get(0).recordNumber()).as("a place of another log: from the first record")
                            .isEqualTo(1L);
                }
            }
        }
    }

    @Test
    @DisplayName("T-0524 (R8): when every follower's recording starts after the place, a consumer's reader stops and "
            + "says how far; the members removed the front of their recordings by their retention")
    void aReaderBehindTheKeptOutputStops() {
        Path dir = SpikeCluster.workDir("follower-behind");
        int term = 64 * 1024; // the recording's term, and the archive's segment files: a few hundred records each
        try (SpikeCluster zero = new SpikeCluster(dir, 3, new SpikeVenue(new int[] {1}, 1 << 12, 0), "backoff",
                2_000, 1 << 14, term, term);
                ClusterCommandClient a = zero.client(1, (request, outcome, command) -> { })) {
            zero.awaitLeader(TIMEOUT);
            Place first = null;
            for (long id = 1; id <= 1_500; id++) {
                order(a, 1, id);
            }
            SpikeCluster.await(() -> a.unacknowledged() == 0, TIMEOUT, a::poll, "the orders applied");
            String host = SpikeCluster.host();
            List<Place> given = new CopyOnWriteArrayList<>();
            OutputFollower.Settings settings = new OutputFollower.Settings(
                    List.of(ShardSource.ofIngressEndpoints(zero.ingressEndpoints())), zero.clientAeronDirectory(),
                    host + ":" + zero.sparePort(0), host + ":0", host + ":0");
            try (OutputFollower reading = new OutputFollower(settings, OutputFollower.Rules.FROM_THE_FIRST,
                    recording(given), "unused")) {
                reading.startPolled();
                SpikeCluster.await(() -> {
                    reading.poll();
                    return !given.isEmpty();
                }, TIMEOUT, () -> { }, "the first record");
                first = given.get(0);
            }
            // The segment files' times are of whole seconds on some file systems.
            java.util.concurrent.locks.LockSupport.parkNanos(1_100_000_000L);
            long[] next = {10_000L};
            int[] turns = {0};
            Runnable trading = () -> { // entries keep coming, as on a venue that trades, and the members trim
                a.poll();
                if (turns[0]++ % 2_000 == 0) {
                    order(a, 1, next[0]++);
                    zero.askTrim();
                }
            };
            SpikeCluster.await(zero::everyMemberTrimmed, TIMEOUT, trading, "every member to remove the front of its "
                    + "output recording");
            Place place = first;
            OutputFollower.Settings again = new OutputFollower.Settings(
                    List.of(ShardSource.ofIngressEndpoints(zero.ingressEndpoints())), zero.clientAeronDirectory(),
                    host + ":" + zero.sparePort(1), host + ":0", host + ":0");
            try (OutputFollower behind = new OutputFollower(again, new OutputFollower.Rules(
                    (shard, firstIncarnation) -> place, true, OutputFollower.ForkList.parse("")), recording(given),
                    "unused")) {
                behind.startPolled();
                SpikeCluster.await(() -> {
                    behind.poll();
                    return behind.failure(0) != null;
                }, TIMEOUT, () -> { }, "the reader to stop");
                assertThat(behind.failure(0)).contains("every member that is not the leader starts after")
                        .contains("needs record 2").contains("records between are no longer kept");
            }
        }
    }

    private static OutputFollower.Handler recording(final List<Place> given) {
        return new OutputFollower.Handler() {
            @Override
            public void onRecord(final int shard, final Place place, final DirectBuffer buffer, final int offset,
                    final int length) {
                given.add(place);
            }

            @Override
            public void startedAt(final int shard, final long firstRecordNumber) {
            }
        };
    }

    @Test
    @DisplayName("T-0524: the listed forks are read from the setting, each as shard and incarnation in hex")
    void theListedForksAreRead() {
        OutputFollower.ForkList forks = OutputFollower.ForkList.parse(" 0:ab12 , 3:ff ,");

        assertThat(forks.listed(0, 0xab12L)).isTrue();
        assertThat(forks.listed(3, 0xffL)).isTrue();
        assertThat(forks.listed(1, 0xab12L)).isFalse();
        assertThat(OutputFollower.ForkList.parse("").listed(0, 1L)).isFalse();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> OutputFollower.ForkList.parse("0-ab"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("market.output.resume-after-fork");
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
