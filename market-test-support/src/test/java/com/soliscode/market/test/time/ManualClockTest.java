/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.time;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `ManualClock`: deterministic time advance and fixed instant.
@Tag("unit")
class ManualClockTest {

    @Test
    @DisplayName("should return epoch by default")
    void shouldReturnEpochByDefault() {
        ManualClock clock = new ManualClock();
        assertThat(clock.instant()).isEqualTo(Instant.EPOCH);
    }

    @Test
    @DisplayName("should return given start time")
    void shouldReturnGivenStartTime() {
        Instant start = Instant.parse("2026-04-05T10:00:00Z");
        ManualClock clock = new ManualClock(start);
        assertThat(clock.instant()).isEqualTo(start);
    }

    @Test
    @DisplayName("should advance by duration")
    void shouldAdvanceByDuration() {
        ManualClock clock = new ManualClock(Instant.EPOCH);
        clock.advance(Duration.ofSeconds(30));
        assertThat(clock.instant()).isEqualTo(Instant.EPOCH.plusSeconds(30));
    }

    @Test
    @DisplayName("should advance multiple times")
    void shouldAdvanceMultipleTimes() {
        ManualClock clock = new ManualClock(Instant.EPOCH);
        clock.advance(Duration.ofSeconds(10));
        clock.advance(Duration.ofMinutes(1));
        assertThat(clock.instant()).isEqualTo(Instant.EPOCH.plusSeconds(70));
    }

    @Test
    @DisplayName("should set now overriding current value")
    void shouldSetNowOverridingCurrentValue() {
        ManualClock clock = new ManualClock(Instant.EPOCH);
        Instant target = Instant.parse("2026-12-25T00:00:00Z");
        clock.setNow(target);
        assertThat(clock.instant()).isEqualTo(target);
    }

    @Test
    @DisplayName("should return utc zone")
    void shouldReturnUtcZone() {
        ManualClock clock = new ManualClock();
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
    }

    @Test
    @DisplayName("should return same instance for with zone")
    void shouldReturnSameInstanceForWithZone() {
        ManualClock clock = new ManualClock();
        assertThat(clock.withZone(ZoneOffset.ofHours(5))).isSameAs(clock);
    }

    @Test
    @DisplayName("should return correct millis")
    void shouldReturnCorrectMillis() {
        Instant start = Instant.ofEpochMilli(123456789L);
        ManualClock clock = new ManualClock(start);
        assertThat(clock.millis()).isEqualTo(123456789L);
    }

    @Test
    @DisplayName("should support sub millisecond precision")
    void shouldSupportSubMillisecondPrecision() {
        // Instant supports nanos; millis() truncates but instant() preserves
        Instant start = Instant.ofEpochSecond(100, 500_000);
        ManualClock clock = new ManualClock(start);
        assertThat(clock.instant().getNano()).isEqualTo(500_000);
    }
}
