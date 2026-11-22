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

/// Tests for `DailyVolumeStore`: daily volume tracking, checkLimits, resetAll.
/// AC-PT-59 through AC-PT-66.
@Tag("unit")
class DailyVolumeStoreTest {

    private DailyVolumeStore store;

    @BeforeEach
    void setUp() {
        store = new DailyVolumeStore();
    }

    @Test
    @DisplayName("should create new record when first access")
    void shouldCreateNewRecordWhenFirstAccess() {
        DailyVolumeRecord record = store.getOrCreate(1, 100);
        assertThat(record).isNotNull();
        assertThat(record.dailyCumQty()).isZero();
    }

    @Test
    @DisplayName("should return same record when accessed twice")
    void shouldReturnSameRecordWhenAccessedTwice() {
        DailyVolumeRecord first = store.getOrCreate(1, 100);
        DailyVolumeRecord second = store.getOrCreate(1, 100);
        assertThat(second).isSameAs(first);
    }

    // AC-PT-59: fill tracking
    @Test
    @DisplayName("should track fills")
    void shouldTrackFills() {
        store.onFill(1, 100, 50L, 250_000L);
        store.onFill(1, 100, 30L, 150_000L);
        DailyVolumeRecord record = store.getOrCreate(1, 100);
        assertThat(record.dailyCumQty()).isEqualTo(80L);
        assertThat(record.dailyCumNotional()).isEqualTo(400_000L);
    }

    // AC-PT-60: different accounts isolated
    @Test
    @DisplayName("should isolate by account and instrument")
    void shouldIsolateByAccountAndInstrument() {
        store.onFill(1, 100, 50L, 250_000L);
        store.onFill(2, 100, 30L, 150_000L);
        assertThat(store.getOrCreate(1, 100).dailyCumQty()).isEqualTo(50L);
        assertThat(store.getOrCreate(2, 100).dailyCumQty()).isEqualTo(30L);
    }

    // AC-PT-61: checkLimits passes
    @Test
    @DisplayName("should accept order when within daily limits")
    void shouldAcceptOrderWhenWithinDailyLimits() {
        store.onFill(1, 100, 50L, 250_000L);
        assertThat(store.checkLimits(1, 100, 10L, 50_000L, 100L, 1_000_000L)).isTrue();
    }

    // AC-PT-62: checkLimits rejects on qty
    @Test
    @DisplayName("should reject order when daily qty breached")
    void shouldRejectOrderWhenDailyQtyBreached() {
        store.onFill(1, 100, 90L, 450_000L);
        assertThat(store.checkLimits(1, 100, 20L, 100_000L, 100L, -1)).isFalse();
    }

    // AC-PT-63: checkLimits rejects on notional
    @Test
    @DisplayName("should reject order when daily notional breached")
    void shouldRejectOrderWhenDailyNotionalBreached() {
        store.onFill(1, 100, 10L, 900_000L);
        assertThat(store.checkLimits(1, 100, 5L, 200_000L, -1, 1_000_000L)).isFalse();
    }

    // AC-PT-64: resetAll
    @Test
    @DisplayName("should reset all records on market open")
    void shouldResetAllRecordsOnMarketOpen() {
        store.onFill(1, 100, 50L, 250_000L);
        store.onFill(2, 200, 30L, 150_000L);
        store.resetAll();
        assertThat(store.getOrCreate(1, 100).dailyCumQty()).isZero();
        assertThat(store.getOrCreate(2, 200).dailyCumQty()).isZero();
    }

    // AC-PT-65: single reset
    @Test
    @DisplayName("should reset single record")
    void shouldResetSingleRecord() {
        store.onFill(1, 100, 50L, 250_000L);
        store.onFill(2, 200, 30L, 150_000L);
        store.reset(1, 100);
        assertThat(store.getOrCreate(1, 100).dailyCumQty()).isZero();
        assertThat(store.getOrCreate(2, 200).dailyCumQty()).isEqualTo(30L);
    }

    @Test
    @DisplayName("should not throw when reset nonexistent record")
    void shouldNotThrowWhenResetNonexistentRecord() {
        // no-op
        store.reset(999, 999);
    }

    // AC-PT-66: size tracking
    @Test
    @DisplayName("should track size")
    void shouldTrackSize() {
        assertThat(store.size()).isZero();
        store.getOrCreate(1, 100);
        store.getOrCreate(2, 200);
        assertThat(store.size()).isEqualTo(2);
    }

    @Test
    @DisplayName("should iterate all records")
    void shouldIterateAllRecords() {
        store.onFill(1, 100, 10L, 50_000L);
        store.onFill(2, 200, 20L, 100_000L);
        int[] count = {0};
        store.forEach((key, record) -> count[0]++);
        assertThat(count[0]).isEqualTo(2);
    }
}
