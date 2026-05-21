package com.soliscode.market.marketdata;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;

import org.jctools.queues.SpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookChanged;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0111: `BookChangeConsumer` no longer drives the broker — the
/// matching thread does that synchronously via `InstrumentProcessor`'s
/// `matchingEventListener` slot. The consumer's role is reduced to
/// buffer recycling, observability sink offer, and lag tracking.
@Tag("unit")
class BookChangeConsumerTest {

    private static final int INSTRUMENT = 3;

    private DepthCacheStore store;
    private DepthCacheEntry entry;
    private Deque<BookChanged> eventQueue;
    private List<Object> released;

    @BeforeEach
    void setUp() {
        store = new DepthCacheStore(1);
        entry = new DepthCacheEntry(5, "AAPL", EnumSet.of(FieldGroup.DEPTH));
        // Pre-populate the entry as if the matching thread had already applied
        // an update before the consumer pumped the buffer through.
        store.register(INSTRUMENT, entry);

        eventQueue = new ArrayDeque<>();
        released = new ArrayList<>();
    }

    @Test
    void processEvents_returnsCount_ofDrainedEvents() {
        BookChangeConsumer consumer = consumer(null);
        eventQueue.add(bookChanged(INSTRUMENT, 1, 0));
        eventQueue.add(bookChanged(INSTRUMENT, 1, 0));

        int processed = consumer.processEvents();

        assertThat(processed).isEqualTo(2);
    }

    @Test
    void processEvents_releasesBufferForEveryEventIncludingUnknownInstrument() {
        BookChangeConsumer consumer = consumer(null);
        eventQueue.add(bookChanged(999 /* not registered */, 1, 0));

        consumer.processEvents();

        assertThat(released).hasSize(1);
    }

    @Test
    void processEvents_offersToSinkQueueWhenConfigured() {
        // The matching thread is what mutates the cache entry; for this
        // test we seed the entry directly so the sink record sees real
        // depth values.
        entry.applyDelta(new com.soliscode.market.api.BookDelta() {
            @Override public long sequenceNumber() { return 1L; }
            @Override public int instrumentId() { return INSTRUMENT; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int e) { return 0; }
            @Override public long price(final int e) { return 100_0000L; }
            @Override public long quantity(final int e) { return 50L; }
            @Override public int updateAction(final int e) { return 0; }
            @Override public int orderCount(final int e) { return 0; }
        });

        SpscArrayQueue<MarketDataPoint> sinkQueue = new SpscArrayQueue<>(8);
        BookChangeConsumer consumer = consumer(sinkQueue);
        eventQueue.add(bookChanged(INSTRUMENT, 1, 0));

        consumer.processEvents();

        MarketDataPoint point = sinkQueue.poll();
        assertThat(point).isNotNull();
        assertThat(point.instrumentId()).isEqualTo(INSTRUMENT);
    }

    @Test
    void lastAppliedPosition_advancesPerEvent() {
        BookChangeConsumer consumer = consumer(null);
        assertThat(consumer.lastAppliedPosition()).isEqualTo(-1L);

        eventQueue.add(bookChanged(INSTRUMENT, 0, 0));
        eventQueue.add(bookChanged(INSTRUMENT, 0, 0));
        consumer.processEvents();

        assertThat(consumer.lastAppliedPosition()).isEqualTo(1L);
    }

    @Test
    void stop_causesRunToTerminate() throws InterruptedException {
        BookChangeConsumer consumer = consumer(null);
        Thread t = new Thread(consumer::run);
        t.start();
        consumer.stop();
        t.join(2_000);
        assertThat(t.isAlive()).isFalse();
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    @SuppressWarnings("NullAway")
    private BookChangeConsumer consumer(final @Nullable SpscArrayQueue<MarketDataPoint> sinkQueue) {
        return new BookChangeConsumer(
                store,
                eventQueue::poll,
                released::add,
                sinkQueue,
                /*lagMonitor=*/ null);
    }

    private static BookChanged bookChanged(final int instrumentId, final int bids, final int asks) {
        return new BookChanged() {
            @Override public int instrumentId() { return instrumentId; }
            @Override public int bidLevelCount() { return bids; }
            @Override public int askLevelCount() { return asks; }
            @Override public long bidPrice(final int l) { return 100_0000L; }
            @Override public long bidQuantity(final int l) { return 50L; }
            @Override public long askPrice(final int l) { return 101_0000L; }
            @Override public long askQuantity(final int l) { return 30L; }
        };
    }
}
