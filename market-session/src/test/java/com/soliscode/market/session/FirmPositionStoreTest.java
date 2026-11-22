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

/// Tests for `FirmPositionStore`: per-firm position tracking.
/// AC-PT-57, AC-PT-58.
@Tag("unit")
class FirmPositionStoreTest {

    private FirmPositionStore store;

    @BeforeEach
    void setUp() {
        store = new FirmPositionStore();
    }

    @Test
    @DisplayName("should create new record when first access")
    void shouldCreateNewRecordWhenFirstAccess() {
        PositionRecord record = store.getOrCreate(10, 100);
        assertThat(record).isNotNull();
        assertThat(record.longQty()).isZero();
        assertThat(record.shortQty()).isZero();
    }

    @Test
    @DisplayName("should return same record when accessed twice")
    void shouldReturnSameRecordWhenAccessedTwice() {
        PositionRecord first = store.getOrCreate(10, 100);
        PositionRecord second = store.getOrCreate(10, 100);
        assertThat(second).isSameAs(first);
    }

    // AC-PT-57: firm-level fill tracking
    @Test
    @DisplayName("should track fills per firm")
    void shouldTrackFillsPerFirm() {
        store.onFill(10, 100, 0, 50L);
        store.onFill(10, 100, 1, 20L);
        PositionRecord record = store.getOrCreate(10, 100);
        assertThat(record.longQty()).isEqualTo(50L);
        assertThat(record.shortQty()).isEqualTo(20L);
    }

    // AC-PT-58: different firms get different records
    @Test
    @DisplayName("should isolate by firm id")
    void shouldIsolateByFirmId() {
        store.onFill(10, 100, 0, 50L);
        store.onFill(20, 100, 0, 30L);
        assertThat(store.getOrCreate(10, 100).longQty()).isEqualTo(50L);
        assertThat(store.getOrCreate(20, 100).longQty()).isEqualTo(30L);
    }

    @Test
    @DisplayName("should reset single record")
    void shouldResetSingleRecord() {
        store.onFill(10, 100, 0, 100L);
        store.reset(10, 100, 5L, 3L);
        PositionRecord record = store.getOrCreate(10, 100);
        assertThat(record.longQty()).isEqualTo(5L);
        assertThat(record.shortQty()).isEqualTo(3L);
    }

    @Test
    @DisplayName("should track size")
    void shouldTrackSize() {
        assertThat(store.size()).isZero();
        store.getOrCreate(10, 100);
        store.getOrCreate(20, 200);
        assertThat(store.size()).isEqualTo(2);
    }
}
