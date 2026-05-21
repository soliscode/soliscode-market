package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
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
    void should_returnNull_whenInstrumentNotCached() {
        assertThat(cache.get(1)).isNull();
    }

    @Test
    void should_returnZeroBestBid_whenInstrumentNotCached() {
        assertThat(cache.getBestBid(1)).isEqualTo(0L);
    }

    @Test
    void should_returnZeroBestAsk_whenInstrumentNotCached() {
        assertThat(cache.getBestAsk(1)).isEqualTo(0L);
    }

    @Test
    void should_updateAndGetBestPrices() {
        cache.update(1, 10000L, 10100L);
        assertThat(cache.getBestBid(1)).isEqualTo(10000L);
        assertThat(cache.getBestAsk(1)).isEqualTo(10100L);
    }

    @Test
    void should_isolatePerInstrument() {
        cache.update(1, 10000L, 10100L);
        cache.update(2, 20000L, 20100L);
        assertThat(cache.getBestBid(1)).isEqualTo(10000L);
        assertThat(cache.getBestBid(2)).isEqualTo(20000L);
    }

    @Test
    void should_overwriteOnSubsequentUpdate() {
        cache.update(1, 10000L, 10100L);
        cache.update(1, 10050L, 10150L);
        assertThat(cache.getBestBid(1)).isEqualTo(10050L);
        assertThat(cache.getBestAsk(1)).isEqualTo(10150L);
    }

    @Test
    void should_reportCorrectSize() {
        assertThat(cache.size()).isEqualTo(0);
        cache.update(1, 10000L, 10100L);
        assertThat(cache.size()).isEqualTo(1);
        cache.update(2, 20000L, 20100L);
        assertThat(cache.size()).isEqualTo(2);
    }

    @Test
    void should_returnBestPricesObject() {
        cache.update(1, 10000L, 10100L);
        BestPriceCache.BestPrices prices = cache.get(1);
        assertThat(prices).isNotNull();
        assertThat(prices.bestBidPx()).isEqualTo(10000L);
        assertThat(prices.bestAskPx()).isEqualTo(10100L);
    }
}
