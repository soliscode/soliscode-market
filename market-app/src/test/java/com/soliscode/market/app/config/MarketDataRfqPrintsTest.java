/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import com.soliscode.market.api.MatchingEventListener;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.cluster.RfqProtocol;
import com.soliscode.market.marketdata.ClusterFeedSequence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/// T-0617 (ADR 067, section 3): an orchestrated market-data process's RFQ prints from RFQ's output: once per trade,
/// from the requester's leg, none while catching up, into the broker on the feed's thread with RFQ's shard in the
/// record context; and its wiring with and without RFQ's settings.
@Tag("unit")
class MarketDataRfqPrintsTest {

    private static final Place PLACE = new Place(1L, 1L, 15, 1L, 0, 1L, 0L);
    private static final long TIME_MS = 1_700_000_000_123L;

    private final FakeSource source = new FakeSource();

    /// An RFQ event, of the fields a print reads.
    private record Ev(int eventType, long tradeId, int side) implements RfqEvent {
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long rfqId() { return 4L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 3; }
        @Override public long price() { return 1_000_000L; }
        @Override public long quantity() { return 5L; }
        @Override public long transactTimeMs() { return TIME_MS; }
    }

    private static Ev leg(final long tradeId, final int side) {
        return new Ev(RfqEvent.TRADE_EXECUTED, tradeId, side);
    }

    /// The output as a test gives it.
    private static final class FakeSource implements MarketDataRfqPrints.Source {
        volatile boolean caughtUp;
        boolean started;
        boolean closed;

        @Override
        public void start() {
            started = true;
        }

        @Override
        public boolean caughtUp() {
            return caughtUp;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /// A print as the broker was given it.
    private record Print(long tradeId, boolean buy, long nanos, int shard, String thread) {
    }

    private static List<Print> drain(final MarketDataRfqPrints prints) {
        List<Print> got = new ArrayList<>();
        prints.drain((instrument, tradeId, price, quantity, buy, nanos) -> got.add(
                new Print(tradeId, buy, nanos, 0, Thread.currentThread().getName())));
        return got;
    }

    @Test
    @DisplayName("each trade is printed once from its requester's leg, and none while catching up")
    void eachTradeIsPrintedOnceAndNoneWhileCatchingUp() {
        MarketDataRfqPrints prints = new MarketDataRfqPrints(handler -> source, 8, null);

        prints.onEvent(PLACE, leg(1L, 0));
        prints.onEvent(PLACE, leg(1L, 1));
        assertThat(prints.caughtUp()).isFalse();
        assertThat(drain(prints)).as("the past is not printed again").isEmpty();

        source.caughtUp = true;
        prints.onEvent(PLACE, leg(1L, 1));
        prints.onEvent(PLACE, new Ev(RfqEvent.RFQ_ENDED, 0L, 0));
        prints.onEvent(PLACE, leg(2L, 1));
        prints.onEvent(PLACE, leg(2L, 0));
        prints.onEvent(PLACE, leg(3L, 0));
        prints.onEvent(PLACE, leg(3L, 1));

        assertThat(prints.caughtUp()).isTrue();
        assertThat(drain(prints)).extracting(Print::tradeId, Print::buy, Print::nanos).containsExactly(
                org.assertj.core.groups.Tuple.tuple(2L, false, TimeUnit.MILLISECONDS.toNanos(TIME_MS)),
                org.assertj.core.groups.Tuple.tuple(3L, true, TimeUnit.MILLISECONDS.toNanos(TIME_MS)));
        assertThat(drain(prints)).isEmpty();
    }

    @Test
    @DisplayName("a full ring holds the reader back rather than drop a print, until it closes")
    void aFullRingHoldsTheReaderBack() throws Exception {
        MarketDataRfqPrints prints = new MarketDataRfqPrints(handler -> source, 2, null);
        source.caughtUp = true;
        Thread reader = new Thread(() -> {
            for (long trade = 1; trade <= 3; trade++) {
                prints.onEvent(PLACE, leg(trade, 0));
            }
        });
        reader.start();
        List<Print> got = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (got.size() < 3 && System.nanoTime() < deadline) {
            got.addAll(drain(prints));
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        reader.join(10_000);
        assertThat(got).extracting(Print::tradeId).containsExactly(1L, 2L, 3L);

        Thread held = new Thread(() -> {
            for (long trade = 4; trade <= 6; trade++) {
                prints.onEvent(PLACE, leg(trade, 0));
            }
        });
        held.start();
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        prints.close();
        held.join(10_000);
        assertThat(held.isAlive()).as("a closed reader stops waiting").isFalse();
        assertThat(drain(prints)).extracting(Print::tradeId).containsExactly(4L, 5L);
        assertThat(source.closed).isTrue();
    }

    @Test
    @DisplayName("the feed hands the prints to the broker on its own thread, under RFQ's shard, and starts them")
    void theFeedHandsThePrintsToTheBrokerOnItsThread() throws Exception {
        MatchingEventListener broker = mock(MatchingEventListener.class);
        ClusterFeedSequence sequence = new ClusterFeedSequence();
        List<Print> got = new CopyOnWriteArrayList<>();
        doAnswer(call -> {
            got.add(new Print(call.getArgument(1), call.getArgument(4), call.getArgument(5), sequence.shard(),
                    Thread.currentThread().getName()));
            return null;
        }).when(broker).onRfqTrade(anyInt(), anyLong(), anyLong(), anyLong(), anyBoolean(), anyLong());
        MarketDataClusterFeed feed = new MarketDataClusterFeed(broker, sequence);
        MarketDataRfqPrints prints = new MarketDataRfqPrints(handler -> source, 8, null);
        feed.rfqPrints(prints);
        source.caughtUp = true;
        prints.onEvent(PLACE, leg(9L, 0));

        feed.start();
        assertThat(source.started).isTrue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (got.isEmpty() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        feed.close();

        assertThat(got).singleElement().satisfies(p -> {
            assertThat(p.tradeId()).as("the bare trade number").isEqualTo(9L);
            assertThat(p.shard()).isEqualTo(RfqProtocol.SHARD);
            assertThat(p.thread()).isEqualTo("md-cluster-feed");
        });
        assertThat(source.closed).as("closed with the feed").isTrue();
    }

    @Test
    @DisplayName("a print the broker fails is logged and the feed goes on")
    void aFailedPrintIsLoggedAndTheFeedGoesOn() {
        MatchingEventListener broker = mock(MatchingEventListener.class);
        doAnswer(call -> {
            throw new IllegalStateException("broker down");
        }).when(broker).onRfqTrade(anyInt(), anyLong(), anyLong(), anyLong(), anyBoolean(), anyLong());
        MarketDataClusterFeed feed = new MarketDataClusterFeed(broker, new ClusterFeedSequence());
        MarketDataRfqPrints prints = new MarketDataRfqPrints(handler -> source, 8, null);
        feed.rfqPrints(prints);
        source.caughtUp = true;
        prints.onEvent(PLACE, leg(9L, 0));

        assertThat(feed.pollOnce()).isZero();
        assertThat(feed.pollOnce()).isZero();
    }

    private static StandardEnvironment environment(final Map<String, Object> settings) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", settings));
        return environment;
    }

    @Test
    @DisplayName("a market-data process prints no RFQ without RFQ's hosts, and reads RFQ's output with them")
    void itPrintsRfqOnlyWithItsSettings() {
        MatchingEventListener broker = mock(MatchingEventListener.class);
        MarketDataClusterFeed feed = new MarketDataClusterFeed(broker, new ClusterFeedSequence());
        assertThat(MarketDataClusterFeedConfiguration.withRfqPrints(feed, environment(Map.of()), "/tmp/aeron"))
                .isNull();

        MarketDataRfqPrints prints = MarketDataClusterFeedConfiguration.withRfqPrints(feed, environment(Map.of(
                "market.rfq.output.hosts", "10.0.0.7", "market.rfq.output.base-port", "40400",
                "market.rfq.output.replay-endpoint", "10.0.0.4:41300", "market.rfq.output.host", "md-host")),
                "/tmp/aeron");
        assertThat(prints).isNotNull();
        assertThat(prints.caughtUp()).isFalse();
        assertThat(feed.pollOnce()).as("the feed drains the prints").isZero();
        feed.close();
        verify(broker, never()).onRfqTrade(anyInt(), anyLong(), anyLong(), anyLong(), anyBoolean(), anyLong());

        assertThatThrownBy(() -> MarketDataRfqPrints.of(environment(Map.of("market.rfq.output.hosts", "10.0.0.7")),
                "/tmp/aeron")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.rfq.output.base-port");
    }
}
