package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class LastTradePriceCacheTest {

    private LastTradePriceCache cache;

    @BeforeEach
    void setUp() {
        cache = new LastTradePriceCache(16);
    }

    @Test
    void should_returnNull_whenInstrumentNotCached() {
        assertThat(cache.get(1)).isNull();
    }

    @Test
    void should_returnZero_whenGetLastPriceOnEmptyCache() {
        assertThat(cache.getLastPrice(1)).isEqualTo(0L);
    }

    @Test
    void should_updateClobPrice_and_retrieve() {
        cache.updateClob(1, 10050L);
        assertThat(cache.get(1)).isNotNull();
        assertThat(cache.get(1).clobLastPx()).isEqualTo(10050L);
        assertThat(cache.get(1).lastUpdateSource()).isEqualTo(0);
    }

    @Test
    void should_updateRfqPrice_and_retrieve() {
        cache.updateRfq(1, 10100L);
        assertThat(cache.get(1)).isNotNull();
        assertThat(cache.get(1).rfqLastPx()).isEqualTo(10100L);
        assertThat(cache.get(1).lastUpdateSource()).isEqualTo(1);
    }

    @Test
    void should_trackSourceCorrectly_when_clobThenRfq() {
        cache.updateClob(1, 10050L);
        cache.updateRfq(1, 10100L);
        assertThat(cache.get(1).lastUpdateSource()).isEqualTo(1);
    }

    @Test
    void should_returnClobPrice_fromGetForPriceBand_when_clobIsMoreRecent() {
        cache.updateRfq(1, 9900L);
        cache.updateClob(1, 10000L);
        // lastUpdateSource=0 (CLOB), so getForPriceBand should return CLOB price
        assertThat(cache.getForPriceBand(1)).isEqualTo(10000L);
    }

    @Test
    void should_returnRfqPrice_fromGetForPriceBand_when_rfqIsMoreRecent() {
        cache.updateClob(1, 10000L);
        cache.updateRfq(1, 10100L);
        // lastUpdateSource=1 (RFQ), so getForPriceBand should return RFQ price
        assertThat(cache.getForPriceBand(1)).isEqualTo(10100L);
    }

    @Test
    void should_returnClobOnly_fromGetForStopTrigger() {
        cache.updateClob(1, 10000L);
        cache.updateRfq(1, 10100L);
        assertThat(cache.getForStopTrigger(1)).isEqualTo(10000L);
    }

    @Test
    void should_returnZero_fromGetForStopTrigger_when_noClobPrice() {
        cache.updateRfq(1, 10100L);
        assertThat(cache.getForStopTrigger(1)).isEqualTo(0L);
    }

    @Test
    void should_seedFromReferencePriceStore() {
        cache.seed(1, 5000L, 5100L);
        assertThat(cache.get(1).clobLastPx()).isEqualTo(5000L);
        assertThat(cache.get(1).rfqLastPx()).isEqualTo(5100L);
    }

    @Test
    void should_isolatePerInstrument() {
        cache.updateClob(1, 10000L);
        cache.updateClob(2, 20000L);
        assertThat(cache.getLastPrice(1)).isEqualTo(10000L);
        assertThat(cache.getLastPrice(2)).isEqualTo(20000L);
    }

    @Test
    void should_returnZero_fromGetForPriceBand_when_notCached() {
        assertThat(cache.getForPriceBand(999)).isEqualTo(0L);
    }

    @Test
    void should_reportCorrectSize() {
        assertThat(cache.size()).isEqualTo(0);
        cache.updateClob(1, 100L);
        assertThat(cache.size()).isEqualTo(1);
    }
}
