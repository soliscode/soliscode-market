/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should return null when instrument not cached")
    void shouldReturnNullWhenInstrumentNotCached() {
        assertThat(cache.get(1)).isNull();
    }

    @Test
    @DisplayName("should return zero when get last price on empty cache")
    void shouldReturnZeroWhenGetLastPriceOnEmptyCache() {
        assertThat(cache.getLastPrice(1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should update clob price and retrieve")
    void shouldUpdateClobPriceAndRetrieve() {
        cache.updateClob(1, 10050L);
        assertThat(cache.get(1)).isNotNull();
        assertThat(cache.get(1).clobLastPx()).isEqualTo(10050L);
        assertThat(cache.get(1).lastUpdateSource()).isEqualTo(0);
    }

    @Test
    @DisplayName("should update rfq price and retrieve")
    void shouldUpdateRfqPriceAndRetrieve() {
        cache.updateRfq(1, 10100L);
        assertThat(cache.get(1)).isNotNull();
        assertThat(cache.get(1).rfqLastPx()).isEqualTo(10100L);
        assertThat(cache.get(1).lastUpdateSource()).isEqualTo(1);
    }

    @Test
    @DisplayName("should track source correctly when clob then rfq")
    void shouldTrackSourceCorrectlyWhenClobThenRfq() {
        cache.updateClob(1, 10050L);
        cache.updateRfq(1, 10100L);
        assertThat(cache.get(1).lastUpdateSource()).isEqualTo(1);
    }

    @Test
    @DisplayName("should return clob price from get for price band when clob is more recent")
    void shouldReturnClobPriceFromGetForPriceBandWhenClobIsMoreRecent() {
        cache.updateRfq(1, 9900L);
        cache.updateClob(1, 10000L);
        // lastUpdateSource=0 (CLOB), so getForPriceBand should return CLOB price
        assertThat(cache.getForPriceBand(1)).isEqualTo(10000L);
    }

    @Test
    @DisplayName("should return rfq price from get for price band when rfq is more recent")
    void shouldReturnRfqPriceFromGetForPriceBandWhenRfqIsMoreRecent() {
        cache.updateClob(1, 10000L);
        cache.updateRfq(1, 10100L);
        // lastUpdateSource=1 (RFQ), so getForPriceBand should return RFQ price
        assertThat(cache.getForPriceBand(1)).isEqualTo(10100L);
    }

    @Test
    @DisplayName("should return clob only from get for stop trigger")
    void shouldReturnClobOnlyFromGetForStopTrigger() {
        cache.updateClob(1, 10000L);
        cache.updateRfq(1, 10100L);
        assertThat(cache.getForStopTrigger(1)).isEqualTo(10000L);
    }

    @Test
    @DisplayName("should return zero from get for stop trigger when no clob price")
    void shouldReturnZeroFromGetForStopTriggerWhenNoClobPrice() {
        cache.updateRfq(1, 10100L);
        assertThat(cache.getForStopTrigger(1)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should seed from reference price store")
    void shouldSeedFromReferencePriceStore() {
        cache.seed(1, 5000L, 5100L);
        assertThat(cache.get(1).clobLastPx()).isEqualTo(5000L);
        assertThat(cache.get(1).rfqLastPx()).isEqualTo(5100L);
    }

    @Test
    @DisplayName("should isolate per instrument")
    void shouldIsolatePerInstrument() {
        cache.updateClob(1, 10000L);
        cache.updateClob(2, 20000L);
        assertThat(cache.getLastPrice(1)).isEqualTo(10000L);
        assertThat(cache.getLastPrice(2)).isEqualTo(20000L);
    }

    @Test
    @DisplayName("should return zero from get for price band when not cached")
    void shouldReturnZeroFromGetForPriceBandWhenNotCached() {
        assertThat(cache.getForPriceBand(999)).isEqualTo(0L);
    }

    @Test
    @DisplayName("should report correct size")
    void shouldReportCorrectSize() {
        assertThat(cache.size()).isEqualTo(0);
        cache.updateClob(1, 100L);
        assertThat(cache.size()).isEqualTo(1);
    }
}
