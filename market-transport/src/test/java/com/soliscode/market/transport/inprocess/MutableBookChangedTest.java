package com.soliscode.market.transport.inprocess;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("unit")
class MutableBookChangedTest {

    @Test
    void should_initializeWithZeroLevelCounts() {
        MutableBookChanged bc = new MutableBookChanged(5);
        assertThat(bc.bidLevelCount()).isEqualTo(0);
        assertThat(bc.askLevelCount()).isEqualTo(0);
    }

    @Test
    void should_setAndGetBidLevel() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(1);
        bc.setBidLevel(0, 10000L, 100L);

        assertThat(bc.bidPrice(0)).isEqualTo(10000L);
        assertThat(bc.bidQuantity(0)).isEqualTo(100L);
    }

    @Test
    void should_setAndGetAskLevel() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.askLevelCount(1);
        bc.setAskLevel(0, 10100L, 200L);

        assertThat(bc.askPrice(0)).isEqualTo(10100L);
        assertThat(bc.askQuantity(0)).isEqualTo(200L);
    }

    @Test
    void should_supportMultipleLevels() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(3);
        bc.setBidLevel(0, 10000L, 100L);
        bc.setBidLevel(1, 9900L, 200L);
        bc.setBidLevel(2, 9800L, 300L);

        assertThat(bc.bidPrice(2)).isEqualTo(9800L);
        assertThat(bc.bidQuantity(2)).isEqualTo(300L);
    }

    @Test
    void should_resetLevelCountsToZero() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(3);
        bc.askLevelCount(2);
        bc.reset();

        assertThat(bc.bidLevelCount()).isEqualTo(0);
        assertThat(bc.askLevelCount()).isEqualTo(0);
    }

    @Test
    void should_setAndGetInstrumentId() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.instrumentId(42);
        assertThat(bc.instrumentId()).isEqualTo(42);
    }

    @Test
    void should_reportMaxDepth() {
        MutableBookChanged bc = new MutableBookChanged(10);
        assertThat(bc.maxDepth()).isEqualTo(10);
    }

    @Test
    void should_rejectNonPositiveMaxDepth() {
        assertThatThrownBy(() -> new MutableBookChanged(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MutableBookChanged(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_throwException_when_levelIndexOutOfBounds() {
        MutableBookChanged bc = new MutableBookChanged(3);
        assertThatThrownBy(() -> bc.setBidLevel(3, 10000L, 100L))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
        assertThatThrownBy(() -> bc.setAskLevel(3, 10000L, 100L))
                .isInstanceOf(ArrayIndexOutOfBoundsException.class);
    }

    @Test
    void should_preserveArraysAfterReset_when_resetCalled() {
        MutableBookChanged bc = new MutableBookChanged(5);
        bc.bidLevelCount(2);
        bc.setBidLevel(0, 10000L, 100L);
        bc.setBidLevel(1, 9900L, 200L);
        bc.reset();

        // Arrays retain old values after reset (caller must not rely on reset clearing arrays)
        assertThat(bc.bidPrice(0)).isEqualTo(10000L);
        assertThat(bc.bidPrice(1)).isEqualTo(9900L);
    }
}
