package com.soliscode.market.marketdata;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.UpdateAction;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0111: `BookChangeConsumer.drainBookDeltaEvents()` is now a buffer-
/// recycling pump only — the matching thread fans events through the
/// broker directly via `InstrumentProcessor`'s `matchingEventListener`
/// slot. This test verifies the pump semantics (drain count, buffer
/// release, ordering).
@Tag("unit")
class BookChangeConsumerDeltaTest {

    private static final int INSTRUMENT = 7;

    private DepthCacheStore store;
    private Deque<BookDelta> deltaQueue;
    private List<BookDelta> released;

    @BeforeEach
    void setUp() {
        store = new DepthCacheStore(1);
        store.register(INSTRUMENT, new DepthCacheEntry(5, "AAPL",
                EnumSet.of(FieldGroup.DEPTH)));

        deltaQueue = new ArrayDeque<>();
        released = new ArrayList<>();
    }

    @Test
    void drainReleasesEveryBuffer() {
        BookChangeConsumer consumer = newConsumer();
        deltaQueue.add(addBid(/*seq=*/11L, /*price=*/100_0000L, /*qty=*/50L));

        int processed = consumer.processEvents();

        assertThat(processed).isEqualTo(1);
        assertThat(released).hasSize(1);
    }

    @Test
    void drainProcessesMultipleDeltasInOrder() {
        BookChangeConsumer consumer = newConsumer();
        deltaQueue.add(addBid(/*seq=*/1L, 100_0000L, 10L));
        deltaQueue.add(addAsk(/*seq=*/2L, 101_0000L, 15L));
        deltaQueue.add(modifyBid(/*seq=*/3L, 100_0000L, 25L));

        int processed = consumer.processEvents();

        assertThat(processed).isEqualTo(3);
        assertThat(released).extracting(BookDelta::sequenceNumber)
                .containsExactly(1L, 2L, 3L);
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    private BookChangeConsumer newConsumer() {
        return new BookChangeConsumer(
                store,
                /*bookChangedSource=*/ () -> null,
                /*bufferReleaser=*/ obj -> { },
                /*bookDeltaSource=*/ deltaQueue::poll,
                /*bookDeltaReleaser=*/ released::add,
                /*sinkQueue=*/ null,
                /*lagMonitor=*/ null);
    }

    private static BookDelta addBid(final long seq, final long price, final long qty) {
        return delta(seq, new DeltaEntry(0, UpdateAction.ADD, price, qty, 0));
    }

    private static BookDelta addAsk(final long seq, final long price, final long qty) {
        return delta(seq, new DeltaEntry(1, UpdateAction.ADD, price, qty, 0));
    }

    private static BookDelta modifyBid(final long seq, final long price, final long qty) {
        return delta(seq, new DeltaEntry(0, UpdateAction.MODIFY, price, qty, 0));
    }

    private static BookDelta delta(final long seq, final DeltaEntry entry) {
        return new BookDelta() {
            @Override public long sequenceNumber() { return seq; }
            @Override public int instrumentId() { return INSTRUMENT; }
            @Override public int entryCount() { return 1; }
            @Override public int side(final int e) { return entry.side; }
            @Override public long price(final int e) { return entry.price; }
            @Override public long quantity(final int e) { return entry.qty; }
            @Override public int updateAction(final int e) {
                return entry.action.fixWireValue();
            }
            @Override public int orderCount(final int e) { return entry.orderCount; }
        };
    }

    private record DeltaEntry(int side, UpdateAction action, long price,
                              long qty, int orderCount) { }
}
