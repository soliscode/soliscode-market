/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.cluster;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.cluster.SpikeCluster;
import com.soliscode.market.cluster.SpikeVenue;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.checkpoint.FileCheckpointStore;
import com.soliscode.market.eventfeed.market.BookProjection;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.venue.VenueProjections;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0524 (ADR 063, section 4; #524's boxes 4 and 6) — the event feed over two real shards' output recordings (shard
/// 0 of three members, instrument 1; shard 1 of one member, instrument 2):
///
/// - `trades` and `trade-stats` from the shards' fills, keyed by instrument, each record with its `eventId`;
/// - (`book` from the shards' market data is [BookDepthsTest]'s: the test venue here writes its market data in an
///   encoding of its own, which the feed passes over);
/// - a feed restarted from its checkpoint (the places and the projections' state) sends nothing again and goes on;
/// - a feed that starts cold sends every trade again, each with the same key and `eventId`, which a reader drops.
@org.junit.jupiter.api.Tag("integration")
class ClusterOutputClusterTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final OutputFollower.ForkList NONE = (shard, incarnation) -> false;

    private long nextOrderId = 1;
    private int port;

    @Test
    @DisplayName("trades and stats from the shards' output; a restart from the checkpoint repeats nothing, "
            + "and a cold start repeats every trade with the same key and eventId")
    void theFeedReadsTheShardsOutput(@TempDir final Path dir) throws Exception {
        Path checkpoint = dir.resolve("feed.checkpoint");
        try (SpikeCluster zero = shard("feed-output-a", 1, 0, 3); SpikeCluster one = shard("feed-output-b", 2, 1, 1);
                ClusterCommandClient a = zero.client(1, (request, outcome, command) -> { });
                ClusterCommandClient b = one.client(1, (request, outcome, command) -> { })) {
            send(a, order(1, 0, 100L, 5L)); // rests on shard 0
            trade(b, 2, 10L);
            applied(a);
            applied(b);

            InMemoryFeedSink first = new InMemoryFeedSink();
            try (Feed feed = new Feed(zero, one, checkpoint, first)) {
                feed.until(() -> trades(first).size() == 2);
                feed.work(200);
            }
            List<String> firstIds = eventIds(first);
            assertThat(firstIds).as("both sides, each its own record").hasSize(2).doesNotHaveDuplicates()
                    .allMatch(id -> id.split(":").length == 4);
            assertThat(trades(first)).allMatch(t -> t.key().equals("2"));
            assertThat(first.row(TradeStatsProjection.ENTITY, "2").orElseThrow().fields())
                    .containsEntry("tradeCount", 1L).containsEntry("volume", 10L);

            trade(b, 2, 20L);
            applied(b);
            InMemoryFeedSink resumed = new InMemoryFeedSink();
            try (Feed feed = new Feed(zero, one, checkpoint, resumed)) {
                feed.until(() -> trades(resumed).size() == 2);
                feed.work(200);
            }
            assertThat(trades(resumed)).as("only the trade written since").hasSize(2)
                    .allMatch(t -> Long.valueOf(20L).equals(t.record().fields().get("qty")));
            assertThat(resumed.row(TradeStatsProjection.ENTITY, "2").orElseThrow().fields())
                    .as("the stats go on from the checkpoint").containsEntry("tradeCount", 2L)
                    .containsEntry("volume", 30L);

            Files.delete(checkpoint);
            InMemoryFeedSink cold = new InMemoryFeedSink();
            try (Feed feed = new Feed(zero, one, checkpoint, cold)) {
                feed.until(() -> trades(cold).size() == 4);
            }
            assertThat(eventIds(cold)).as("every trade again, with the same identities").containsAll(firstIds)
                    .containsAll(eventIds(resumed));
        }
    }

    @Test
    @DisplayName("a shard on a new log (new directories) makes every shard start again, cold: its trades are read from "
            + "its first record, and the projections reset")
    void aNewLogStartsEveryShardCold(@TempDir final Path dir) throws Exception {
        Path checkpoint = dir.resolve("feed.checkpoint");
        try (SpikeCluster one = shard("feed-output-d", 2, 1, 1);
                ClusterCommandClient b = one.client(1, (request, outcome, command) -> { })) {
            try (SpikeCluster zero = shard("feed-output-c", 1, 0, 1);
                    ClusterCommandClient a = zero.client(1, (request, outcome, command) -> { })) {
                trade(a, 1, 10L);
                applied(a);
                InMemoryFeedSink first = new InMemoryFeedSink();
                try (Feed feed = new Feed(zero, one, checkpoint, first)) {
                    feed.until(() -> trades(first).size() == 2);
                }
            }
            try (SpikeCluster zero = shard("feed-output-e", 1, 0, 1); // shard 0 again: a new log
                    ClusterCommandClient a = zero.client(1, (request, outcome, command) -> { })) {
                trade(a, 1, 30L);
                applied(a);
                InMemoryFeedSink again = new InMemoryFeedSink();
                try (Feed feed = new Feed(zero, one, checkpoint, again)) {
                    feed.until(() -> trades(again).size() == 2);
                    feed.work(200);
                }
                assertThat(trades(again)).as("the new log's trade, from its first record").hasSize(2)
                        .allMatch(t -> Long.valueOf(30L).equals(t.record().fields().get("qty")));
                assertThat(again.row(TradeStatsProjection.ENTITY, "1").orElseThrow().fields())
                        .as("the projections reset: the old log's trade is not counted").containsEntry("tradeCount", 1L)
                        .containsEntry("volume", 30L);
            }
        }
    }

    /// The feed's runtime over the two shards, as `market-event-feed` builds it on a cluster.
    private final class Feed implements AutoCloseable {
        private final FeedRuntime runtime;
        private final InMemoryFeedSink sink;

        Feed(final SpikeCluster zero, final SpikeCluster one, final Path checkpoint, final InMemoryFeedSink into) {
            String host = SpikeCluster.host();
            OutputFollower.Settings settings = new OutputFollower.Settings(
                    List.of(ShardSource.ofIngressEndpoints(zero.ingressEndpoints()),
                            ShardSource.ofIngressEndpoints(one.ingressEndpoints())),
                    zero.clientAeronDirectory(), host + ":" + zero.sparePort(port++), host + ":0", host + ":0");
            this.sink = into;
            ClusterOutput output = new ClusterOutput(settings, NONE);
            VenueProjections projections = VenueProjections.standardForOutput(null, System::currentTimeMillis, output);
            runtime = FeedRuntime.builder()
                    .source(output.events(), projections.eventLog())
                    .source(output.books(), projections.bookChanged())
                    .stateful(projections.stateful())
                    .stateful(List.of(output))
                    .sink(into)
                    .checkpointStore(new FileCheckpointStore(checkpoint, List.of()))
                    .checkpointIntervalMillis(10)
                    .build();
        }

        void until(final java.util.function.BooleanSupplier done) {
            try {
                SpikeCluster.await(() -> {
                    runtime.doWork();
                    return done.getAsBoolean();
                }, TIMEOUT, () -> { }, "the feed's rows");
            } catch (final IllegalStateException e) {
                throw new AssertionError("the feed's rows: trades " + trades(sink).size() + ", books "
                        + sink.rows(BookProjection.ENTITY).keySet() + ", stats "
                        + sink.rows(TradeStatsProjection.ENTITY).keySet() + ", status " + runtime.status(), e);
            }
        }

        com.soliscode.market.eventfeed.FeedStatus status() {
            return runtime.status();
        }

        void work(final int cycles) {
            for (int i = 0; i < cycles; i++) {
                runtime.doWork();
            }
        }

        @Override
        public void close() {
            runtime.close();
        }
    }

    private static List<InMemoryFeedSink.Event> trades(final InMemoryFeedSink sink) {
        return sink.events(TradeStatsProjection.TRADES);
    }

    private static List<String> eventIds(final InMemoryFeedSink sink) {
        List<String> ids = new ArrayList<>();
        for (final InMemoryFeedSink.Event trade : trades(sink)) {
            assertThat(trade.record().version()).isEqualTo(4);
            Map<String, Object> fields = trade.record().fields();
            ids.add((String) fields.get("eventId"));
        }
        return ids;
    }

    private static SpikeCluster shard(final String name, final int instrument, final int shard, final int members) {
        SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir(name), members,
                new SpikeVenue(new int[] {instrument}, 1 << 10, shard), "backoff", 2_000, 1 << 14);
        cluster.awaitLeader(TIMEOUT);
        return cluster;
    }

    private void trade(final ClusterCommandClient client, final int instrument, final long quantity) {
        send(client, order(instrument, 0, 100L, quantity));
        send(client, order(instrument, 1, 100L, quantity));
    }

    private MutableMatchingCommand order(final int instrument, final int side, final long price, final long quantity) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrument).orderId(nextOrderId++).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(quantity).timeInForce(TimeInForce.GTC.wireValue()).accountId(7).firmId(1)
                .clOrdId("");
    }

    private static void send(final ClusterCommandClient client, final MutableMatchingCommand command) {
        SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, client::poll, "room");
    }

    private static void applied(final ClusterCommandClient client) {
        SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the requests applied");
    }
}
