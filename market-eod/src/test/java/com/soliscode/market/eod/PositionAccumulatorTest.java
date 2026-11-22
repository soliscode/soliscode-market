/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class PositionAccumulatorTest {

    @Test
    @DisplayName("should start with zero")
    void shouldStartWithZero() {
        PositionAccumulator acc = new PositionAccumulator();
        assertThat(acc.longQty).isEqualTo(0L);
        assertThat(acc.shortQty).isEqualTo(0L);
        assertThat(acc.settledFillCount).isEqualTo(0);
    }

    @Test
    @DisplayName("should compute net qty")
    void shouldComputeNetQty() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 100;
        acc.shortQty = 40;
        assertThat(acc.netQty()).isEqualTo(60L);
    }

    @Test
    @DisplayName("should compute gross traded")
    void shouldComputeGrossTraded() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 100;
        acc.shortQty = 40;
        assertThat(acc.grossTraded()).isEqualTo(140L);
    }

    @Test
    @DisplayName("should reset all fields")
    void shouldResetAllFields() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 100;
        acc.shortQty = 40;
        acc.settledFillCount = 5;
        acc.reset();
        assertThat(acc.longQty).isEqualTo(0L);
        assertThat(acc.shortQty).isEqualTo(0L);
        assertThat(acc.settledFillCount).isEqualTo(0);
    }

    @Test
    @DisplayName("should handle negative net qty")
    void shouldHandleNegativeNetQty() {
        PositionAccumulator acc = new PositionAccumulator();
        acc.longQty = 30;
        acc.shortQty = 100;
        assertThat(acc.netQty()).isEqualTo(-70L);
    }
}
