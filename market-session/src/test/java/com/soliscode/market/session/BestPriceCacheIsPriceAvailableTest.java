/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.PegType;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `BestPriceCache.isPriceAvailable()`. Feature 025 (Peg Orders).
@Tag("unit")
class BestPriceCacheIsPriceAvailableTest {

    private static final int INSTRUMENT_ID = 1;
    private static final int BUY  = 0;
    private static final int SELL = 1;

    private BestPriceCache cache;

    @BeforeEach
    void setUp() {
        cache = new BestPriceCache(16);
    }

    // --- Absent instrument ---

    @Test
    @DisplayName("should return false for bid peg when instrument absent")
    void shouldReturnFalseForBidPegWhenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for ask peg when instrument absent")
    void shouldReturnFalseForAskPegWhenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for mid peg when instrument absent")
    void shouldReturnFalseForMidPegWhenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for market peg buy when instrument absent")
    void shouldReturnFalseForMarketPegBuyWhenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for market peg sell when instrument absent")
    void shouldReturnFalseForMarketPegSellWhenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), SELL, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for none when instrument absent")
    void shouldReturnFalseForNoneWhenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.NONE.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- BID_PEG ---

    @Test
    @DisplayName("should return true for bid peg when best bid positive")
    void shouldReturnTrueForBidPegWhenBestBidPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    @DisplayName("should return false for bid peg when best bid zero")
    void shouldReturnFalseForBidPegWhenBestBidZero() {
        cache.update(INSTRUMENT_ID, 0L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- ASK_PEG ---

    @Test
    @DisplayName("should return true for ask peg when best ask positive")
    void shouldReturnTrueForAskPegWhenBestAskPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    @DisplayName("should return false for ask peg when best ask zero")
    void shouldReturnFalseForAskPegWhenBestAskZero() {
        cache.update(INSTRUMENT_ID, 10000L, 0L);
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- MID_PEG ---

    @Test
    @DisplayName("should return true for mid peg when both best bid and best ask positive")
    void shouldReturnTrueForMidPegWhenBothBestBidAndBestAskPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    @DisplayName("should return false for mid peg when best bid zero")
    void shouldReturnFalseForMidPegWhenBestBidZero() {
        cache.update(INSTRUMENT_ID, 0L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for mid peg when best ask zero")
    void shouldReturnFalseForMidPegWhenBestAskZero() {
        cache.update(INSTRUMENT_ID, 10000L, 0L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for mid peg when both zero")
    void shouldReturnFalseForMidPegWhenBothZero() {
        cache.update(INSTRUMENT_ID, 0L, 0L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- MARKET_PEG ---

    @Test
    @DisplayName("should return true for market peg buy when best ask positive")
    void shouldReturnTrueForMarketPegBuyWhenBestAskPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    @DisplayName("should return false for market peg buy when best ask zero")
    void shouldReturnFalseForMarketPegBuyWhenBestAskZero() {
        cache.update(INSTRUMENT_ID, 10000L, 0L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return true for market peg sell when best bid positive")
    void shouldReturnTrueForMarketPegSellWhenBestBidPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), SELL, INSTRUMENT_ID)).isTrue();
    }

    @Test
    @DisplayName("should return false for market peg sell when best bid zero")
    void shouldReturnFalseForMarketPegSellWhenBestBidZero() {
        cache.update(INSTRUMENT_ID, 0L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), SELL, INSTRUMENT_ID)).isFalse();
    }

    // --- NONE ---

    @Test
    @DisplayName("should return false for none even when prices available")
    void shouldReturnFalseForNoneEvenWhenPricesAvailable() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.NONE.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
        assertThat(cache.isPriceAvailable(PegType.NONE.wireValue(), SELL, INSTRUMENT_ID)).isFalse();
    }

    // --- Zero bid and zero ask ---

    @Test
    @DisplayName("should return false for bid peg when both zero")
    void shouldReturnFalseForBidPegWhenBothZero() {
        cache.update(INSTRUMENT_ID, 0L, 0L);
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    @DisplayName("should return false for ask peg when both zero")
    void shouldReturnFalseForAskPegWhenBothZero() {
        cache.update(INSTRUMENT_ID, 0L, 0L);
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }
}
