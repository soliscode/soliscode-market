package com.soliscode.market.test.time;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `ManualNanosecondClock`: deterministic nanosecond time.
@Tag("unit")
class ManualNanosecondClockTest {

    @Test
    void should_returnZero_byDefault() {
        ManualNanosecondClock clock = new ManualNanosecondClock();
        assertThat(clock.nanoTime()).isEqualTo(0L);
    }

    @Test
    void should_returnGivenStartNanos() {
        ManualNanosecondClock clock = new ManualNanosecondClock(1_000_000L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_000L);
    }

    @Test
    void should_setNanos() {
        ManualNanosecondClock clock = new ManualNanosecondClock();
        clock.setNanos(42L);
        assertThat(clock.nanoTime()).isEqualTo(42L);
    }

    @Test
    void should_advanceNanos() {
        ManualNanosecondClock clock = new ManualNanosecondClock(100L);
        clock.advanceNanos(50L);
        assertThat(clock.nanoTime()).isEqualTo(150L);
    }

    @Test
    void should_advanceNanos_multipleTimes() {
        ManualNanosecondClock clock = new ManualNanosecondClock(0L);
        clock.advanceNanos(10L);
        clock.advanceNanos(20L);
        clock.advanceNanos(30L);
        assertThat(clock.nanoTime()).isEqualTo(60L);
    }

    @Test
    void should_advanceMillis() {
        ManualNanosecondClock clock = new ManualNanosecondClock(0L);
        clock.advanceMillis(5L);
        assertThat(clock.nanoTime()).isEqualTo(5_000_000L);
    }

    @Test
    void should_combineNanosAndMillisAdvance() {
        ManualNanosecondClock clock = new ManualNanosecondClock(0L);
        clock.advanceMillis(1L);
        clock.advanceNanos(500L);
        assertThat(clock.nanoTime()).isEqualTo(1_000_500L);
    }

    @Test
    void should_handleLargeValues() {
        ManualNanosecondClock clock = new ManualNanosecondClock(Long.MAX_VALUE - 100L);
        assertThat(clock.nanoTime()).isEqualTo(Long.MAX_VALUE - 100L);
    }
}
