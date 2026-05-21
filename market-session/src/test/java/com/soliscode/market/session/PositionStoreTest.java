package com.soliscode.market.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `PositionStore`: composite key encoding, position tracking, checkLimits.
/// AC-018-*, AC-PT-54 through AC-PT-70.
@Tag("unit")
class PositionStoreTest {

    private PositionStore store;

    @BeforeEach
    void setUp() {
        store = new PositionStore();
    }

    // --- compositeKey ---

    @Test
    void should_encodeCompositeKey_correctly() {
        long key = PositionStore.compositeKey(1, 2);
        // Upper 32 bits = 1, lower 32 bits = 2
        assertThat((int) (key >> 32)).isEqualTo(1);
        assertThat((int) key).isEqualTo(2);
    }

    @Test
    void should_encodeCompositeKey_withLargeValues() {
        long key = PositionStore.compositeKey(Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertThat((int) (key >> 32)).isEqualTo(Integer.MAX_VALUE);
        assertThat((int) key).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void should_encodeDistinctKeys_for_differentPairs() {
        long key1 = PositionStore.compositeKey(1, 2);
        long key2 = PositionStore.compositeKey(2, 1);
        assertThat(key1).isNotEqualTo(key2);
    }

    // --- getOrCreate ---

    @Test
    void should_createNewRecord_when_firstAccess() {
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record).isNotNull();
        assertThat(record.longQty()).isZero();
        assertThat(record.shortQty()).isZero();
    }

    @Test
    void should_returnSameRecord_when_accessedTwice() {
        PositionRecord first = store.getOrCreate(1, 100);
        PositionRecord second = store.getOrCreate(1, 100);
        assertThat(second).isSameAs(first);
    }

    @Test
    void should_returnDifferentRecords_for_differentAccounts() {
        PositionRecord r1 = store.getOrCreate(1, 100);
        PositionRecord r2 = store.getOrCreate(2, 100);
        assertThat(r1).isNotSameAs(r2);
    }

    @Test
    void should_returnDifferentRecords_for_differentInstruments() {
        PositionRecord r1 = store.getOrCreate(1, 100);
        PositionRecord r2 = store.getOrCreate(1, 200);
        assertThat(r1).isNotSameAs(r2);
    }

    // --- onFill ---

    // AC-PT-54: buy fill increments longQty
    @Test
    void should_incrementLongQty_when_buyFill() {
        store.onFill(1, 100, 0, 50L);
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record.longQty()).isEqualTo(50L);
    }

    // AC-PT-55: sell fill increments shortQty
    @Test
    void should_incrementShortQty_when_sellFill() {
        store.onFill(1, 100, 1, 30L);
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record.shortQty()).isEqualTo(30L);
    }

    // AC-PT-56: multiple fills accumulate
    @Test
    void should_accumulateFills() {
        store.onFill(1, 100, 0, 50L);
        store.onFill(1, 100, 0, 25L);
        store.onFill(1, 100, 1, 10L);
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record.longQty()).isEqualTo(75L);
        assertThat(record.shortQty()).isEqualTo(10L);
    }

    // --- checkLimits ---

    // AC-PT-67: position limit breach
    @Test
    void should_rejectOrder_when_positionLimitBreached() {
        // long=90
        store.onFill(1, 100, 0, 90L);
        assertThat(store.checkLimits(1, 100, 0, 20L, 100L, -1, -1)).isFalse();
    }

    // AC-PT-70: position limit within bounds
    @Test
    void should_acceptOrder_when_withinPositionLimits() {
        // long=50
        store.onFill(1, 100, 0, 50L);
        assertThat(store.checkLimits(1, 100, 0, 10L, 100L, -1, -1)).isTrue();
    }

    // --- reset ---

    @Test
    void should_resetPosition_when_adminResetCalled() {
        store.onFill(1, 100, 0, 500L);
        store.reset(1, 100, 10L, 5L);
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record.longQty()).isEqualTo(10L);
        assertThat(record.shortQty()).isEqualTo(5L);
    }

    // --- size ---

    @Test
    void should_trackSize() {
        assertThat(store.size()).isZero();
        store.getOrCreate(1, 100);
        assertThat(store.size()).isEqualTo(1);
        store.getOrCreate(2, 100);
        assertThat(store.size()).isEqualTo(2);
    }

    // --- forEach ---

    @Test
    void should_iterateAllRecords() {
        store.onFill(1, 100, 0, 10L);
        store.onFill(2, 200, 1, 20L);
        int[] count = {0};
        store.forEach((key, record) -> count[0]++);
        assertThat(count[0]).isEqualTo(2);
    }
}
