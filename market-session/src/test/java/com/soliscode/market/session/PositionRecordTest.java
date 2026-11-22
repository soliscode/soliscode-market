/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `PositionRecord`: fill tracking, reset, limit checks.
@Tag("unit")
class PositionRecordTest {

    @Test
    @DisplayName("should start at zero when default constructed")
    void shouldStartAtZeroWhenDefaultConstructed() {
        PositionRecord record = new PositionRecord();
        assertThat(record.longQty()).isZero();
        assertThat(record.shortQty()).isZero();
        assertThat(record.netQty()).isZero();
        assertThat(record.grossQty()).isZero();
    }

    @Test
    @DisplayName("should initialize with given values when parameterized constructor")
    void shouldInitializeWithGivenValuesWhenParameterizedConstructor() {
        PositionRecord record = new PositionRecord(100L, 50L);
        assertThat(record.longQty()).isEqualTo(100L);
        assertThat(record.shortQty()).isEqualTo(50L);
        assertThat(record.netQty()).isEqualTo(50L);
        assertThat(record.grossQty()).isEqualTo(150L);
    }

    @Test
    @DisplayName("should increment long qty when buy fill")
    void shouldIncrementLongQtyWhenBuyFill() {
        PositionRecord record = new PositionRecord();
        // Buy
        record.addFill(0, 100L);
        assertThat(record.longQty()).isEqualTo(100L);
        assertThat(record.shortQty()).isZero();
    }

    @Test
    @DisplayName("should increment short qty when sell fill")
    void shouldIncrementShortQtyWhenSellFill() {
        PositionRecord record = new PositionRecord();
        // Sell
        record.addFill(1, 75L);
        assertThat(record.shortQty()).isEqualTo(75L);
        assertThat(record.longQty()).isZero();
    }

    @Test
    @DisplayName("should accumulate multiple fills")
    void shouldAccumulateMultipleFills() {
        PositionRecord record = new PositionRecord();
        record.addFill(0, 100L);
        record.addFill(0, 50L);
        record.addFill(1, 30L);
        assertThat(record.longQty()).isEqualTo(150L);
        assertThat(record.shortQty()).isEqualTo(30L);
        assertThat(record.netQty()).isEqualTo(120L);
        assertThat(record.grossQty()).isEqualTo(180L);
    }

    @Test
    @DisplayName("should reset to given values")
    void shouldResetToGivenValues() {
        PositionRecord record = new PositionRecord(200L, 100L);
        record.reset(10L, 5L);
        assertThat(record.longQty()).isEqualTo(10L);
        assertThat(record.shortQty()).isEqualTo(5L);
    }

    // --- checkLimits ---

    @Test
    @DisplayName("should pass limits when all disabled")
    void shouldPassLimitsWhenAllDisabled() {
        PositionRecord record = new PositionRecord(100L, 100L);
        assertThat(record.checkLimits(0, 1000L, -1, -1, -1)).isTrue();
    }

    // AC-PT-67: net long position limit
    @Test
    @DisplayName("should reject buy when projected net long exceeds max")
    void shouldRejectBuyWhenProjectedNetLongExceedsMax() {
        PositionRecord record = new PositionRecord(90L, 0L);
        // Buying 20 => projectedLong=110, net=110, maxNetLong=100
        assertThat(record.checkLimits(0, 20L, 100L, -1, -1)).isFalse();
    }

    @Test
    @DisplayName("should accept buy when projected net long within max")
    void shouldAcceptBuyWhenProjectedNetLongWithinMax() {
        PositionRecord record = new PositionRecord(90L, 0L);
        assertThat(record.checkLimits(0, 10L, 100L, -1, -1)).isTrue();
    }

    // AC-PT-68: net short position limit
    @Test
    @DisplayName("should reject sell when projected net short exceeds max")
    void shouldRejectSellWhenProjectedNetShortExceedsMax() {
        PositionRecord record = new PositionRecord(0L, 90L);
        // Selling 20 => projectedShort=110, -net=110, maxNetShort=100
        assertThat(record.checkLimits(1, 20L, -1, 100L, -1)).isFalse();
    }

    @Test
    @DisplayName("should accept sell when projected net short within max")
    void shouldAcceptSellWhenProjectedNetShortWithinMax() {
        PositionRecord record = new PositionRecord(0L, 90L);
        assertThat(record.checkLimits(1, 10L, -1, 100L, -1)).isTrue();
    }

    // AC-PT-69: gross position limit
    @Test
    @DisplayName("should reject when projected gross exceeds max")
    void shouldRejectWhenProjectedGrossExceedsMax() {
        PositionRecord record = new PositionRecord(50L, 40L);
        // Buying 20 => projectedGross = 70 + 40 = 110, maxGross=100
        assertThat(record.checkLimits(0, 20L, -1, -1, 100L)).isFalse();
    }

    @Test
    @DisplayName("should accept when projected gross within max")
    void shouldAcceptWhenProjectedGrossWithinMax() {
        PositionRecord record = new PositionRecord(50L, 40L);
        assertThat(record.checkLimits(0, 10L, -1, -1, 100L)).isTrue();
    }

    @Test
    @DisplayName("should accept when limit is exactly zero")
    void shouldAcceptWhenLimitIsExactlyZero() {
        // 0 means check disabled
        PositionRecord record = new PositionRecord(1000L, 1000L);
        assertThat(record.checkLimits(0, 1000L, 0, 0, 0)).isTrue();
    }
}
