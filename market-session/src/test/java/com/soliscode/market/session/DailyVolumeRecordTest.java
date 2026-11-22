/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `DailyVolumeRecord`: fill tracking, reset, limit checks.
@Tag("unit")
class DailyVolumeRecordTest {

    @Test
    @DisplayName("should start at zero when default constructed")
    void shouldStartAtZeroWhenDefaultConstructed() {
        DailyVolumeRecord record = new DailyVolumeRecord();
        assertThat(record.dailyCumQty()).isZero();
        assertThat(record.dailyCumNotional()).isZero();
    }

    @Test
    @DisplayName("should initialize with given values")
    void shouldInitializeWithGivenValues() {
        DailyVolumeRecord record = new DailyVolumeRecord(100L, 500_000L);
        assertThat(record.dailyCumQty()).isEqualTo(100L);
        assertThat(record.dailyCumNotional()).isEqualTo(500_000L);
    }

    @Test
    @DisplayName("should accumulate fills")
    void shouldAccumulateFills() {
        DailyVolumeRecord record = new DailyVolumeRecord();
        record.addFill(50L, 250_000L);
        record.addFill(30L, 150_000L);
        assertThat(record.dailyCumQty()).isEqualTo(80L);
        assertThat(record.dailyCumNotional()).isEqualTo(400_000L);
    }

    @Test
    @DisplayName("should reset to zero")
    void shouldResetToZero() {
        DailyVolumeRecord record = new DailyVolumeRecord(100L, 500_000L);
        record.reset();
        assertThat(record.dailyCumQty()).isZero();
        assertThat(record.dailyCumNotional()).isZero();
    }

    // --- checkLimits ---

    @Test
    @DisplayName("should pass limits when all disabled")
    void shouldPassLimitsWhenAllDisabled() {
        DailyVolumeRecord record = new DailyVolumeRecord(1000L, 10_000_000L);
        assertThat(record.checkLimits(500L, 2_500_000L, -1, -1)).isTrue();
    }

    // AC-PT-73: daily qty limit breach
    @Test
    @DisplayName("should reject when projected qty exceeds max")
    void shouldRejectWhenProjectedQtyExceedsMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(90L, 0L);
        assertThat(record.checkLimits(20L, 0L, 100L, -1)).isFalse();
    }

    @Test
    @DisplayName("should accept when projected qty within max")
    void shouldAcceptWhenProjectedQtyWithinMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(90L, 0L);
        assertThat(record.checkLimits(10L, 0L, 100L, -1)).isTrue();
    }

    // AC-PT-74: daily notional limit breach
    @Test
    @DisplayName("should reject when projected notional exceeds max")
    void shouldRejectWhenProjectedNotionalExceedsMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(0L, 900_000L);
        assertThat(record.checkLimits(0L, 200_000L, -1, 1_000_000L)).isFalse();
    }

    @Test
    @DisplayName("should accept when projected notional within max")
    void shouldAcceptWhenProjectedNotionalWithinMax() {
        DailyVolumeRecord record = new DailyVolumeRecord(0L, 900_000L);
        assertThat(record.checkLimits(0L, 100_000L, -1, 1_000_000L)).isTrue();
    }

    @Test
    @DisplayName("should accept when limits are zero")
    void shouldAcceptWhenLimitsAreZero() {
        DailyVolumeRecord record = new DailyVolumeRecord(1000L, 10_000_000L);
        assertThat(record.checkLimits(500L, 2_500_000L, 0, 0)).isTrue();
    }
}
