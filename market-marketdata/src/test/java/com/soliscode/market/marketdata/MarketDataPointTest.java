/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MarketDataPointTest {

    @Test
    @DisplayName("should store all fields")
    void shouldStoreAllFields() {
        long[] bidPrices = {10000L, 9900L};
        long[] bidQtys = {100L, 200L};
        long[] askPrices = {10100L, 10200L};
        long[] askQtys = {150L, 250L};
        MarketDataPoint p = new MarketDataPoint(
            42, 1234567890L, 2, 2, bidPrices, bidQtys, askPrices, askQtys,
            10050L, 50L, 1, 10500L, 9500L, 9800L, 10000L, 5000L
        );
        assertThat(p.instrumentId()).isEqualTo(42);
        assertThat(p.timestampNanos()).isEqualTo(1234567890L);
        assertThat(p.bidCount()).isEqualTo(2);
        assertThat(p.askCount()).isEqualTo(2);
        assertThat(p.bidPrices()).isEqualTo(bidPrices);
        assertThat(p.bidQtys()).isEqualTo(bidQtys);
        assertThat(p.askPrices()).isEqualTo(askPrices);
        assertThat(p.askQtys()).isEqualTo(askQtys);
        assertThat(p.lastPx()).isEqualTo(10050L);
        assertThat(p.lastQty()).isEqualTo(50L);
        assertThat(p.tradingStatus()).isEqualTo(1);
        assertThat(p.highPx()).isEqualTo(10500L);
        assertThat(p.lowPx()).isEqualTo(9500L);
        assertThat(p.openPx()).isEqualTo(9800L);
        assertThat(p.closePx()).isEqualTo(10000L);
        assertThat(p.totalVolume()).isEqualTo(5000L);
    }

    @Test
    @DisplayName("should support value equality as record")
    void shouldSupportValueEqualityAsRecord() {
        long[] bp = {10000L};
        long[] bq = {100L};
        long[] ap = {10100L};
        long[] aq = {50L};
        MarketDataPoint p1 = new MarketDataPoint(1, 100L, 1, 1, bp, bq, ap, aq,
            0, 0, 0, 0, 0, 0, 0, 0);
        MarketDataPoint p2 = new MarketDataPoint(1, 100L, 1, 1, bp, bq, ap, aq,
            0, 0, 0, 0, 0, 0, 0, 0);
        assertThat(p1).isEqualTo(p2);
    }
}
