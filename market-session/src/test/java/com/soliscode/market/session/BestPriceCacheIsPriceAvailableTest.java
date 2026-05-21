package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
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
    void should_returnFalse_forBidPeg_whenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forAskPeg_whenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forMidPeg_whenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forMarketPeg_buy_whenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forMarketPeg_sell_whenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), SELL, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forNone_whenInstrumentAbsent() {
        assertThat(cache.isPriceAvailable(PegType.NONE.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- BID_PEG ---

    @Test
    void should_returnTrue_forBidPeg_whenBestBidPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    void should_returnFalse_forBidPeg_whenBestBidZero() {
        cache.update(INSTRUMENT_ID, 0L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- ASK_PEG ---

    @Test
    void should_returnTrue_forAskPeg_whenBestAskPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    void should_returnFalse_forAskPeg_whenBestAskZero() {
        cache.update(INSTRUMENT_ID, 10000L, 0L);
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- MID_PEG ---

    @Test
    void should_returnTrue_forMidPeg_whenBothBestBidAndBestAskPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    void should_returnFalse_forMidPeg_whenBestBidZero() {
        cache.update(INSTRUMENT_ID, 0L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forMidPeg_whenBestAskZero() {
        cache.update(INSTRUMENT_ID, 10000L, 0L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forMidPeg_whenBothZero() {
        cache.update(INSTRUMENT_ID, 0L, 0L);
        assertThat(cache.isPriceAvailable(PegType.MID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    // --- MARKET_PEG ---

    @Test
    void should_returnTrue_forMarketPeg_buy_whenBestAskPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), BUY, INSTRUMENT_ID)).isTrue();
    }

    @Test
    void should_returnFalse_forMarketPeg_buy_whenBestAskZero() {
        cache.update(INSTRUMENT_ID, 10000L, 0L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnTrue_forMarketPeg_sell_whenBestBidPositive() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), SELL, INSTRUMENT_ID)).isTrue();
    }

    @Test
    void should_returnFalse_forMarketPeg_sell_whenBestBidZero() {
        cache.update(INSTRUMENT_ID, 0L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.MARKET_PEG.wireValue(), SELL, INSTRUMENT_ID)).isFalse();
    }

    // --- NONE ---

    @Test
    void should_returnFalse_forNone_evenWhenPricesAvailable() {
        cache.update(INSTRUMENT_ID, 10000L, 10100L);
        assertThat(cache.isPriceAvailable(PegType.NONE.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
        assertThat(cache.isPriceAvailable(PegType.NONE.wireValue(), SELL, INSTRUMENT_ID)).isFalse();
    }

    // --- Zero bid and zero ask ---

    @Test
    void should_returnFalse_forBidPeg_whenBothZero() {
        cache.update(INSTRUMENT_ID, 0L, 0L);
        assertThat(cache.isPriceAvailable(PegType.BID_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }

    @Test
    void should_returnFalse_forAskPeg_whenBothZero() {
        cache.update(INSTRUMENT_ID, 0L, 0L);
        assertThat(cache.isPriceAvailable(PegType.ASK_PEG.wireValue(), BUY, INSTRUMENT_ID)).isFalse();
    }
}
