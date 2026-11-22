/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.time;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `ManualNanosecondClock`: deterministic nanosecond time.
@Tag("unit")
class ManualNanosecondClockTest {

    @Test
    @DisplayName("should return zero by default")
    void shouldReturnZeroByDefault() {
        ManualNanosecondClock clock = new ManualNanosecondClock();
        assertThat(clock.nanoTime()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should return given start nanos")
    void shouldReturnGivenStartNanos() {
        ManualNanosecondClock clock = new ManualNanosecondClock(1_000_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_000L);
    }

    @Test
    @DisplayName("should set nanos")
    void shouldSetNanos() {
        ManualNanosecondClock clock = new ManualNanosecondClock();
        clock.setNanos(42L);
        assertThat(clock.nanoTime()).isEqualTo(42L);
    }

    @Test
    @DisplayName("should advance nanos")
    void shouldAdvanceNanos() {
        ManualNanosecondClock clock = new ManualNanosecondClock(100L);
        clock.advanceNanos(50L);
        assertThat(clock.nanoTime()).isEqualTo(150L);
    }

    @Test
    @DisplayName("should advance nanos multiple times")
    void shouldAdvanceNanosMultipleTimes() {
        ManualNanosecondClock clock = new ManualNanosecondClock(0L);
        clock.advanceNanos(10L);
        clock.advanceNanos(20L);
        clock.advanceNanos(30L);
        assertThat(clock.nanoTime()).isEqualTo(60L);
    }

    @Test
    @DisplayName("should advance millis")
    void shouldAdvanceMillis() {
        ManualNanosecondClock clock = new ManualNanosecondClock(0L);
        clock.advanceMillis(5L);
        assertThat(clock.nanoTime()).isEqualTo(5_000_000L);
    }

    @Test
    @DisplayName("should combine nanos and millis advance")
    void shouldCombineNanosAndMillisAdvance() {
        ManualNanosecondClock clock = new ManualNanosecondClock(0L);
        clock.advanceMillis(1L);
        clock.advanceNanos(500L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_500L);
    }

    @Test
    @DisplayName("should handle large values")
    void shouldHandleLargeValues() {
        ManualNanosecondClock clock = new ManualNanosecondClock(Long.MAX_VALUE - 100L);
        assertThat(clock.nanoTime()).isEqualTo(Long.MAX_VALUE - 100L);
    }
}
