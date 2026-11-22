/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class BestPriceCacheTest {

    private BestPriceCache cache;

    @BeforeEach
    void setUp() {
        cache = new BestPriceCache(16);
    }

    @Test
    @DisplayName("should return null when instrument not cached")
    void shouldReturnNullWhenInstrumentNotCached() {
        assertThat(cache.get(1)).isNull();
    }

    @Test
    @DisplayName("should return zero best bid when instrument not cached")
    void shouldReturnZeroBestBidWhenInstrumentNotCached() {
        assertThat(cache.getBestBid(1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should return zero best ask when instrument not cached")
    void shouldReturnZeroBestAskWhenInstrumentNotCached() {
        assertThat(cache.getBestAsk(1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should update and get best prices")
    void shouldUpdateAndGetBestPrices() {
        cache.update(1, 10000L, 10100L);
        assertThat(cache.getBestBid(1)).isEqualTo(10000L);
        assertThat(cache.getBestAsk(1)).isEqualTo(10100L);
    }

    @Test
    @DisplayName("should isolate per instrument")
    void shouldIsolatePerInstrument() {
        cache.update(1, 10000L, 10100L);
        cache.update(2, 20000L, 20100L);
        assertThat(cache.getBestBid(1)).isEqualTo(10000L);
        assertThat(cache.getBestBid(2)).isEqualTo(20000L);
    }

    @Test
    @DisplayName("should overwrite on subsequent update")
    void shouldOverwriteOnSubsequentUpdate() {
        cache.update(1, 10000L, 10100L);
        cache.update(1, 10050L, 10150L);
        assertThat(cache.getBestBid(1)).isEqualTo(10050L);
        assertThat(cache.getBestAsk(1)).isEqualTo(10150L);
    }

    @Test
    @DisplayName("should report correct size")
    void shouldReportCorrectSize() {
        assertThat(cache.size()).isEqualTo(0);
        cache.update(1, 10000L, 10100L);
        assertThat(cache.size()).isEqualTo(1);
        cache.update(2, 20000L, 20100L);
        assertThat(cache.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("should return best prices object")
    void shouldReturnBestPricesObject() {
        cache.update(1, 10000L, 10100L);
        BestPriceCache.BestPrices prices = cache.get(1);
        assertThat(prices).isNotNull();
        assertThat(prices.bestBidPx()).isEqualTo(10000L);
        assertThat(prices.bestAskPx()).isEqualTo(10100L);
    }

    /// T-0323: the poller's thread writes while the order-entry thread reads. New instruments
    /// arriving while a reader reads never break the read, and every written price is then seen.
    @Test
    @DisplayName("a reader on another thread never fails while instruments are added")
    void aReaderOnAnotherThreadNeverFailsWhileInstrumentsAreAdded() throws InterruptedException {
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            try {
                while (!done.get()) {
                    for (int id = 0; id < 500; id++) {
                        long bid = cache.getBestBid(id);
                        if (bid != 0L && bid != id + 1L) {
                            throw new AssertionError("instrument " + id + " read " + bid);
                        }
                        cache.isPriceAvailable((byte) 1, 0, id);
                    }
                }
            } catch (final Throwable t) {
                failure.set(t);
            }
        });
        reader.start();
        for (int id = 0; id < 500; id++) {
            cache.update(id, id + 1L, id + 2L);
        }
        done.set(true);
        reader.join();

        assertThat(failure.get()).isNull();
        assertThat(cache.size()).isEqualTo(500);
        for (int id = 0; id < 500; id++) {
            assertThat(cache.getBestBid(id)).isEqualTo(id + 1L);
            assertThat(cache.getBestAsk(id)).isEqualTo(id + 2L);
        }
    }
}
