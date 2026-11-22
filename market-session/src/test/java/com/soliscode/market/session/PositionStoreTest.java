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
    @DisplayName("should encode composite key correctly")
    void shouldEncodeCompositeKeyCorrectly() {
        long key = PositionStore.compositeKey(1, 2);
        // Upper 32 bits = 1, lower 32 bits = 2
        assertThat((int) (key >> 32)).isEqualTo(1);
        assertThat((int) key).isEqualTo(2);
    }

    @Test
    @DisplayName("should encode composite key with large values")
    void shouldEncodeCompositeKeyWithLargeValues() {
        long key = PositionStore.compositeKey(Integer.MAX_VALUE, Integer.MAX_VALUE);
        assertThat((int) (key >> 32)).isEqualTo(Integer.MAX_VALUE);
        assertThat((int) key).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    @DisplayName("should encode distinct keys for different pairs")
    void shouldEncodeDistinctKeysForDifferentPairs() {
        long key1 = PositionStore.compositeKey(1, 2);
        long key2 = PositionStore.compositeKey(2, 1);
        assertThat(key1).isNotEqualTo(key2);
    }

    // --- getOrCreate ---

    @Test
    @DisplayName("should create new record when first access")
    void shouldCreateNewRecordWhenFirstAccess() {
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record).isNotNull();
        assertThat(record.longQty()).isZero();
        assertThat(record.shortQty()).isZero();
    }

    @Test
    @DisplayName("should return same record when accessed twice")
    void shouldReturnSameRecordWhenAccessedTwice() {
        PositionRecord first = store.getOrCreate(1, 100);
        PositionRecord second = store.getOrCreate(1, 100);
        assertThat(second).isSameAs(first);
    }

    @Test
    @DisplayName("should return different records for different accounts")
    void shouldReturnDifferentRecordsForDifferentAccounts() {
        PositionRecord r1 = store.getOrCreate(1, 100);
        PositionRecord r2 = store.getOrCreate(2, 100);
        assertThat(r1).isNotSameAs(r2);
    }

    @Test
    @DisplayName("should return different records for different instruments")
    void shouldReturnDifferentRecordsForDifferentInstruments() {
        PositionRecord r1 = store.getOrCreate(1, 100);
        PositionRecord r2 = store.getOrCreate(1, 200);
        assertThat(r1).isNotSameAs(r2);
    }

    // --- onFill ---

    // AC-PT-54: buy fill increments longQty
    @Test
    @DisplayName("should increment long qty when buy fill")
    void shouldIncrementLongQtyWhenBuyFill() {
        store.onFill(1, 100, 0, 50L);
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record.longQty()).isEqualTo(50L);
    }

    // AC-PT-55: sell fill increments shortQty
    @Test
    @DisplayName("should increment short qty when sell fill")
    void shouldIncrementShortQtyWhenSellFill() {
        store.onFill(1, 100, 1, 30L);
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record.shortQty()).isEqualTo(30L);
    }

    // AC-PT-56: multiple fills accumulate
    @Test
    @DisplayName("should accumulate fills")
    void shouldAccumulateFills() {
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
    @DisplayName("should reject order when position limit breached")
    void shouldRejectOrderWhenPositionLimitBreached() {
        // long=90
        store.onFill(1, 100, 0, 90L);
        assertThat(store.checkLimits(1, 100, 0, 20L, 100L, -1, -1)).isFalse();
    }

    // AC-PT-70: position limit within bounds
    @Test
    @DisplayName("should accept order when within position limits")
    void shouldAcceptOrderWhenWithinPositionLimits() {
        // long=50
        store.onFill(1, 100, 0, 50L);
        assertThat(store.checkLimits(1, 100, 0, 10L, 100L, -1, -1)).isTrue();
    }

    // --- reset ---

    @Test
    @DisplayName("should reset position when admin reset called")
    void shouldResetPositionWhenAdminResetCalled() {
        store.onFill(1, 100, 0, 500L);
        store.reset(1, 100, 10L, 5L);
        PositionRecord record = store.getOrCreate(1, 100);
        assertThat(record.longQty()).isEqualTo(10L);
        assertThat(record.shortQty()).isEqualTo(5L);
    }

    // --- size ---

    @Test
    @DisplayName("should track size")
    void shouldTrackSize() {
        assertThat(store.size()).isZero();
        store.getOrCreate(1, 100);
        assertThat(store.size()).isEqualTo(1);
        store.getOrCreate(2, 100);
        assertThat(store.size()).isEqualTo(2);
    }

    // --- forEach ---

    @Test
    @DisplayName("should iterate all records")
    void shouldIterateAllRecords() {
        store.onFill(1, 100, 0, 10L);
        store.onFill(2, 200, 1, 20L);
        int[] count = {0};
        store.forEach((key, record) -> count[0]++);
        assertThat(count[0]).isEqualTo(2);
    }
}
