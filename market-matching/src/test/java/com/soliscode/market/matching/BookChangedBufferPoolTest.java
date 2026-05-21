package com.soliscode.market.matching;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `BookChangedBufferPool` and `BookChangedBuffer`: pool round-trip, populate/read.
@Tag("unit")
class BookChangedBufferPoolTest {

    @Test
    void should_returnPreAllocatedBuffer_when_claimed() {
        BookChangedBufferPool pool = new BookChangedBufferPool(4, 5);
        BookChangedBuffer buf = pool.claim();
        assertThat(buf).isNotNull();
    }

    @Test
    void should_returnBufferToPool_when_released() {
        BookChangedBufferPool pool = new BookChangedBufferPool(1, 5);
        BookChangedBuffer first = pool.claim();
        assertThat(first).isNotNull();

        // Pool exhausted
        assertThat(pool.claim()).isNull();

        // Return and reclaim
        pool.release(first);
        BookChangedBuffer second = pool.claim();
        assertThat(second).isSameAs(first);
    }

    @Test
    void should_readCorrectPricesAndQtys_when_populated() {
        BookChangedBuffer buf = new BookChangedBuffer(3);

        long[] bidPrices = {10200L, 10100L, 10000L};
        long[] bidQtys   = {100L,   200L,   300L};
        long[] askPrices = {10300L, 10400L, 10500L};
        long[] askQtys   = {150L,   250L,   350L};

        buf.populate(42, bidPrices, bidQtys, 3, askPrices, askQtys, 3);

        assertThat(buf.instrumentId()).isEqualTo(42);
        assertThat(buf.bidLevelCount()).isEqualTo(3);
        assertThat(buf.askLevelCount()).isEqualTo(3);

        assertThat(buf.bidPrice(0)).isEqualTo(10200L);
        assertThat(buf.bidQuantity(0)).isEqualTo(100L);
        assertThat(buf.bidPrice(2)).isEqualTo(10000L);

        assertThat(buf.askPrice(0)).isEqualTo(10300L);
        assertThat(buf.askQuantity(2)).isEqualTo(350L);
    }

    @Test
    void should_returnNull_when_poolExhausted() {
        BookChangedBufferPool pool = new BookChangedBufferPool(2, 5);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    void should_handlePartialDepth_when_fewerLevelsThanMax() {
        BookChangedBuffer buf = new BookChangedBuffer(5);
        long[] prices = {10000L};
        long[] qtys   = {100L};

        buf.populate(1, prices, qtys, 1, new long[0], new long[0], 0);

        assertThat(buf.bidLevelCount()).isEqualTo(1);
        assertThat(buf.askLevelCount()).isEqualTo(0);
        assertThat(buf.bidPrice(0)).isEqualTo(10000L);
    }
}
