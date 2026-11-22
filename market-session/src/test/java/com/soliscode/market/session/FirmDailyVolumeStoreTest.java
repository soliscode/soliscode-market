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

/// Tests for `FirmDailyVolumeStore`: firm-level daily volume.
@Tag("unit")
class FirmDailyVolumeStoreTest {

    private FirmDailyVolumeStore store;

    @BeforeEach
    void setUp() {
        store = new FirmDailyVolumeStore();
    }

    @Test
    @DisplayName("should create new record when first access")
    void shouldCreateNewRecordWhenFirstAccess() {
        DailyVolumeRecord record = store.getOrCreate(10, 100);
        assertThat(record).isNotNull();
        assertThat(record.dailyCumQty()).isZero();
    }

    @Test
    @DisplayName("should track fills per firm")
    void shouldTrackFillsPerFirm() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(10, 100, 30L, 150_000L);
        DailyVolumeRecord record = store.getOrCreate(10, 100);
        assertThat(record.dailyCumQty()).isEqualTo(80L);
        assertThat(record.dailyCumNotional()).isEqualTo(400_000L);
    }

    @Test
    @DisplayName("should isolate by firm id")
    void shouldIsolateByFirmId() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(20, 100, 30L, 150_000L);
        assertThat(store.getOrCreate(10, 100).dailyCumQty()).isEqualTo(50L);
        assertThat(store.getOrCreate(20, 100).dailyCumQty()).isEqualTo(30L);
    }

    @Test
    @DisplayName("should reset all records")
    void shouldResetAllRecords() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(20, 200, 30L, 150_000L);
        store.resetAll();
        assertThat(store.getOrCreate(10, 100).dailyCumQty()).isZero();
        assertThat(store.getOrCreate(20, 200).dailyCumQty()).isZero();
    }

    @Test
    @DisplayName("should reset single record")
    void shouldResetSingleRecord() {
        store.onFill(10, 100, 50L, 250_000L);
        store.onFill(20, 200, 30L, 150_000L);
        store.reset(10, 100);
        assertThat(store.getOrCreate(10, 100).dailyCumQty()).isZero();
        assertThat(store.getOrCreate(20, 200).dailyCumQty()).isEqualTo(30L);
    }

    @Test
    @DisplayName("should not throw when reset nonexistent record")
    void shouldNotThrowWhenResetNonexistentRecord() {
        // no-op
        store.reset(999, 999);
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
