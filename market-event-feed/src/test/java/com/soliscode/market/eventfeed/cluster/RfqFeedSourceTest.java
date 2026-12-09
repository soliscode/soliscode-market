/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.cluster;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Side;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.eventfeed.EventId;
import com.soliscode.market.eventfeed.FeedRuntime;
import com.soliscode.market.eventfeed.SourceStatus;
import com.soliscode.market.eventfeed.StateCodec;
import com.soliscode.market.eventfeed.checkpoint.Checkpoint;
import com.soliscode.market.eventfeed.checkpoint.CheckpointStore;
import com.soliscode.market.eventfeed.market.TradeStatsProjection;
import com.soliscode.market.eventfeed.sink.InMemoryFeedSink;
import com.soliscode.market.eventfeed.source.FeedSource;
import com.soliscode.market.eventfeed.source.OpenResult;
import com.soliscode.market.transport.codec.sbe.RfqEventCodec;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0617 (ADR 067, section 8): RFQ's output as the feed's source `shard-15`, over a reader that stands in for
/// [RfqOutput] (the records of one RFQ log, given from the start place the source's rules name):
///
/// - `trades` and `trade-stats` rows from RFQ's trade legs, each with its output identity as `eventId`;
/// - its place saved in the `output-places` state under `15:<first incarnation hex>`, only once the sink commits;
/// - a restart from the checkpoint reads on from the place and repeats nothing;
/// - a new log, or a listed fork the place is past, starts RFQ again from its first record and resets RFQ's part
///   of `trade-stats` only, the order book's kept.
@Tag("unit")
class RfqFeedSourceTest {

    private static final long LOG_A = 0xa1L;
    private static final long LOG_B = 0xb2L;
    private static final int INSTRUMENT = 7;
    private static final OutputFollower.ForkList NO_FORKS = (shard, incarnation) -> false;

    private final AtomicLong now = new AtomicLong(1_000L);
    private final Store store = new Store();

    @Test
    @DisplayName("trades and stats from RFQ's trade legs, each with its output identity")
    void tradesAndStatsWithTheirIdentity() {
        Log log = new Log(LOG_A);
        log.trade(51L, 10L);
        log.add(RfqEvent.RFQ_ENDED, 0L, 0L, Side.BUY);

        InMemoryFeedSink sink = new InMemoryFeedSink();
        try (Feed feed = new Feed(log, sink)) {
            feed.work();
            assertThat(feed.status().position()).as("the place's record number").isEqualTo(2L);
            assertThat(feed.status().lag()).isZero();
        }
        assertThat(sink.events(TradeStatsProjection.TRADES)).hasSize(2).allSatisfy(e -> assertThat(e.key())
                .isEqualTo(Integer.toString(INSTRUMENT)));
        assertThat(eventIds(sink)).containsExactly("a1:15:1:1", "a1:15:1:2");
        assertThat(sink.events(TradeStatsProjection.TRADES).get(1).record().fields()).containsEntry("incarnation", "a1")
                .containsEntry("shard", 15L).containsEntry("commandNo", 1L).containsEntry("n", 2L)
                .containsEntry("mechanism", "RFQ").containsEntry("tradeId", 51L);
        assertThat(stats(sink)).containsEntry("tradeCount", 1L).containsEntry("volume", 10L);
    }

    @Test
    @DisplayName("its place is saved under 15:<first incarnation> only once the sink has committed")
    void itsPlaceIsSavedOnceTheSinkCommits() {
        Log log = new Log(LOG_A);
        log.trade(51L, 10L);
        InMemoryFeedSink sink = new InMemoryFeedSink();
        sink.setCommitSucceeds(false);
        try (Feed feed = new Feed(log, sink)) {
            feed.work();
            assertThat(store.saved).as("nothing durable, nothing saved").isNull();
            sink.setCommitSucceeds(true);
            feed.work();
        }
        Map<String, Place> places = store.places();
        assertThat(places).containsOnlyKeys("15:a1");
        assertThat(places.get("15:a1").recordNumber()).isEqualTo(2L);
    }

    @Test
    @DisplayName("a restart from the checkpoint reads on from its place and repeats nothing")
    void aRestartRepeatsNothing() {
        Log log = new Log(LOG_A);
        log.trade(51L, 10L);
        try (Feed feed = new Feed(log, new InMemoryFeedSink())) {
            feed.work();
        }
        log.trade(52L, 20L);
        InMemoryFeedSink again = new InMemoryFeedSink();
        try (Feed feed = new Feed(log, again)) {
            feed.work();
            assertThat(feed.opened).containsExactly(OpenResult.RESUMED);
        }
        assertThat(log.startedAfter).as("asked under RFQ's shard, of this log").containsExactly(-1L, 2L);
        assertThat(eventIds(again)).as("only the trade written since").containsExactly("a1:15:2:1", "a1:15:2:2");
        assertThat(stats(again)).as("the stats go on from the checkpoint").containsEntry("tradeCount", 2L)
                .containsEntry("volume", 30L);
    }

    @Test
    @DisplayName("a new RFQ log starts RFQ from its first record and resets RFQ's part only")
    void aNewLogResetsRfqsPartOnly() {
        Log first = new Log(LOG_A);
        first.trade(51L, 10L);
        try (Feed feed = new Feed(first, new InMemoryFeedSink())) {
            feed.orderBookTrade(5L);
            feed.work();
        }
        Log second = new Log(LOG_B);
        second.trade(61L, 20L);
        InMemoryFeedSink again = new InMemoryFeedSink();
        try (Feed feed = new Feed(second, again)) {
            feed.work();
            assertThat(feed.opened).containsExactly(OpenResult.RESUMED, OpenResult.GAP);
            assertThat(feed.status().gap()).isTrue();
        }
        assertThat(eventIds(again)).containsExactly("b2:15:1:1", "b2:15:1:2");
        assertThat(stats(again)).as("the order book's trade kept, the old log's RFQ trade gone")
                .containsEntry("tradeCount", 2L).containsEntry("volume", 25L);
        assertThat(store.places()).containsOnlyKeys("15:b2");
    }

    @Test
    @DisplayName("a listed fork its place is past starts RFQ again from its first record")
    void aListedForkStartsRfqAgain() {
        Log log = new Log(LOG_A);
        log.trade(51L, 10L);
        try (Feed feed = new Feed(log, new InMemoryFeedSink())) {
            feed.work();
        }
        log.fork = true;
        InMemoryFeedSink again = new InMemoryFeedSink();
        try (Feed feed = new Feed(log, again)) {
            feed.work();
            assertThat(feed.opened).containsExactly(OpenResult.RESUMED, OpenResult.GAP);
        }
        assertThat(eventIds(again)).as("read again from the first record").containsExactly("a1:15:1:1", "a1:15:1:2");
        assertThat(stats(again)).containsEntry("tradeCount", 1L).containsEntry("volume", 10L);
    }

    @Test
    @DisplayName("a reader that stops leaves the source open and reading nothing")
    void aReaderThatStops() {
        Log log = new Log(LOG_A);
        log.failure = "every member starts after the place";
        try (Feed feed = new Feed(log, new InMemoryFeedSink())) {
            feed.work();
            feed.work();
            assertThat(feed.status().open()).isTrue();
            assertThat(feed.status().position()).isEqualTo(FeedSource.NO_POSITION);
        }
    }

    @Test
    @DisplayName("the source opens once until closed, and polls nothing closed")
    void opensOnce() {
        RfqFeedSource source = new RfqFeedSource(new Log(LOG_A), NO_FORKS);
        assertThat(source.name()).isEqualTo("shard-15");
        assertThat(source.poll((record, index) -> { })).isFalse();
        assertThat(source.lag()).isEqualTo(FeedSource.UNKNOWN_LAG);
        assertThat(source.tryOpen(FeedSource.NO_POSITION)).isEqualTo(OpenResult.COLD_START);
        assertThatThrownBy(() -> source.tryOpen(FeedSource.NO_POSITION)).isInstanceOf(IllegalStateException.class);
        source.close();
        assertThat(source.isOpen()).isFalse();
    }

    @Test
    @DisplayName("on a matching cluster, the shards' state holds RFQ's place beside theirs")
    void theShardsStateHoldsRfqsPlace() {
        RfqFeedSource rfq = new RfqFeedSource(new Log(LOG_A), NO_FORKS);
        OutputFollower.Settings settings = RfqOutput.settings(List.of("localhost"), 20_000, "unused", "localhost:0",
                "localhost:0", "localhost:0");
        ClusterOutput output = new ClusterOutput(settings, NO_FORKS).rfq(rfq);
        Map<String, Place> places = new HashMap<>();
        places.put("0:ab", new Place(0xabL, 0xabL, 0, 3L, 1, 3L, 192L));
        places.put("15:a1", place(LOG_A, 4L, 1, 9L));
        StateCodec out = StateCodec.writer();
        ClusterOutput.putPlaces(out, places);
        new BookDepths().save(out);

        output.restoreState(out.toByteArray());

        assertThat(rfq.place()).isEqualTo(place(LOG_A, 4L, 1, 9L));
        assertThat(ClusterOutput.getPlaces(StateCodec.reader(output.saveState()))).isEqualTo(places);
    }

    private static Place place(final long log, final long command, final int count, final long record) {
        return new Place(log, log, RfqProtocol.SHARD, command, count, record, record * 64L);
    }

    private static List<String> eventIds(final InMemoryFeedSink sink) {
        return sink.events(TradeStatsProjection.TRADES).stream()
                .map(e -> (String) e.record().fields().get("eventId")).toList();
    }

    private static Map<String, Object> stats(final InMemoryFeedSink sink) {
        return sink.row(TradeStatsProjection.ENTITY, Integer.toString(INSTRUMENT)).orElseThrow().fields();
    }

    /// The feed's runtime over RFQ's source alone, with `trade-stats`, as the queue runtime builds it.
    private final class Feed implements AutoCloseable {
        private final RfqFeedSource source;
        private final TradeStatsProjection tradeStats;
        private final FeedRuntime runtime;
        private final List<OpenResult> opened = new ArrayList<>();

        Feed(final Log log, final InMemoryFeedSink sink) {
            this.source = new RfqFeedSource(log, log.forks());
            this.tradeStats = new TradeStatsProjection(new SbeCodec(), 0L, 64, now::get).rfqEventIds(source)
                    .eventIds(srcSeq -> EventId.ofOutput(0xcL, 0, srcSeq, 1));
            FeedSource<RfqEvent> watched = new Watched(source, opened);
            this.runtime = FeedRuntime.builder().source(watched, List.of(tradeStats.rfqEvents()))
                    .stateful(List.of(tradeStats, source)).sink(sink).checkpointStore(store).clock(now::get)
                    .checkpointIntervalMillis(1).build();
        }

        void orderBookTrade(final long quantity) {
            tradeStats.outputLog().onRecord(new MutableMatchingEvent().eventType(EventType.EXEC_REPORT.wireValue())
                    .orderId(1L).execType(ExecType.FILL.wireValue()).fillPrice(100L).fillQuantity(quantity)
                    .fillId(1L << 20 | 1L).attribution(INSTRUMENT, Side.BUY.wireValue(), 0), 1L,
                    new InMemoryFeedSink());
        }

        void work() {
            for (int i = 0; i < 5; i++) {
                now.addAndGet(10L);
                runtime.doWork();
            }
        }

        SourceStatus status() {
            return runtime.status().source(RfqFeedSource.NAME).orElseThrow();
        }

        @Override
        public void close() {
            runtime.close();
        }
    }

    /// The source, with each open's answer kept.
    private record Watched(RfqFeedSource source, List<OpenResult> opened) implements FeedSource<RfqEvent> {

        @Override
        public String name() {
            return source.name();
        }

        @Override
        public boolean isOpen() {
            return source.isOpen();
        }

        @Override
        public OpenResult tryOpen(final long resumeAfter) {
            OpenResult result = source.tryOpen(resumeAfter);
            opened.add(result);
            return result;
        }

        @Override
        public boolean poll(final RecordHandler<RfqEvent> handler) {
            return source.poll(handler);
        }

        @Override
        public long position() {
            return source.position();
        }

        @Override
        public long lag() {
            return source.lag();
        }

        @Override
        public void close() {
            source.close();
        }
    }

    /// One RFQ log's records, and readers of it that start after the place the rules name.
    private static final class Log implements RfqFeedSource.Readers {
        private final long firstIncarnation;
        private final List<Place> places = new ArrayList<>();
        private final List<RfqEvent> events = new ArrayList<>();
        private final List<Long> startedAfter = new ArrayList<>();
        private boolean fork;
        private @Nullable String failure;
        private long command;

        Log(final long firstIncarnationArg) {
            this.firstIncarnation = firstIncarnationArg;
        }

        OutputFollower.ForkList forks() {
            return (shard, incarnation) -> fork && shard == RfqProtocol.SHARD && incarnation == firstIncarnation;
        }

        /// A trade's two legs, one command's records.
        void trade(final long tradeId, final long quantity) {
            command++;
            leg(tradeId, quantity, Side.BUY, 1);
            leg(tradeId, quantity, Side.SELL, 2);
        }

        void add(final int type, final long tradeId, final long quantity, final Side side) {
            command++;
            append(type, tradeId, quantity, side, 1);
        }

        private void leg(final long tradeId, final long quantity, final Side side, final int count) {
            append(RfqEvent.TRADE_EXECUTED, tradeId, quantity, side, count);
        }

        private void append(final int type, final long tradeId, final long quantity, final Side side,
                final int count) {
            long record = places.size() + 1L;
            places.add(place(firstIncarnation, command, count, record));
            events.add(new RfqEventCodec.Journaled(type, 3, 0, tradeId + 100, tradeId + 200, INSTRUMENT,
                    side.wireValue(), 100L, quantity, 0L, 0L, 0L, 0L, -1, 0L, 1, tradeId, "", 1, 5_000L));
        }

        @Override
        public RfqFeedSource.Reader open(final OutputFollower.Rules rules, final RfqOutput.Handler handler) {
            Place start = rules.startPlaces().place(RfqProtocol.SHARD, firstIncarnation);
            startedAfter.add(start == null ? -1L : start.recordNumber());
            return new RfqFeedSource.Reader() {
                private int next = start == null ? 0 : (int) start.recordNumber();
                private boolean started;

                @Override
                public int poll() {
                    if (!started) {
                        started = true;
                        handler.startedAt(1L);
                        if (start != null && rules.takeUpAt().listed(RfqProtocol.SHARD, firstIncarnation)) {
                            handler.tookUpAtFork(start, places.get(0), 0L);
                        }
                    }
                    if (failure != null) {
                        return 0;
                    }
                    int work = 0;
                    for (; next < places.size(); next++, work++) {
                        handler.onEvent(places.get(next), events.get(next));
                    }
                    return work;
                }

                @Override
                public @Nullable String failure() {
                    return failure;
                }

                @Override
                public void close() {
                }
            };
        }
    }

    /// The checkpoint, in memory.
    private static final class Store implements CheckpointStore {
        private @Nullable Checkpoint saved;

        @Override
        public Checkpoint load() {
            Checkpoint checkpoint = saved;
            return checkpoint == null ? Checkpoint.EMPTY : checkpoint;
        }

        @Override
        public void save(final Checkpoint checkpoint) {
            saved = checkpoint;
        }

        Map<String, Place> places() {
            Checkpoint checkpoint = Objects.requireNonNull(saved, "no checkpoint saved");
            byte[] state = Objects.requireNonNull(checkpoint.states().get(ClusterOutput.STATE_KEY), "no places");
            return ClusterOutput.getPlaces(StateCodec.reader(state));
        }
    }
}
