/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0218 — the custom venue clock: start, anchor and speed factor.
@Tag("unit")
class ScaledVenueClockTest {

    private static final Instant ANCHOR = Instant.parse("2026-10-08T12:00:00Z");
    private static final Instant START = Instant.parse("2026-01-05T10:00:00Z");

    private final AtomicLong real = new AtomicLong(ANCHOR.toEpochMilli());

    @Test
    @DisplayName("reads the start at the anchor and runs at real speed at rate one")
    void readsTheStartAtTheAnchorAndRunsAtRealSpeedAtRateOne() {
        ScaledVenueClock clock = new ScaledVenueClock(START, ANCHOR, 1.0, real::get);
        assertThat(clock.instant()).isEqualTo(START);

        real.addAndGet(90_000);

        assertThat(clock.instant()).isEqualTo(START.plusSeconds(90));
        assertThat(clock.nanos()).isEqualTo(START.plusSeconds(90).toEpochMilli() * 1_000_000L);
    }

    @Test
    @DisplayName("a speed factor scales elapsed time")
    void aSpeedFactorScalesElapsedTime() {
        ScaledVenueClock fast = new ScaledVenueClock(START, ANCHOR, 60.0, real::get);
        ScaledVenueClock slow = new ScaledVenueClock(START, ANCHOR, 0.5, real::get);
        ScaledVenueClock stopped = new ScaledVenueClock(START, ANCHOR, 0.0, real::get);

        real.addAndGet(10_000);

        assertThat(fast.instant()).as("one real second is one venue minute").isEqualTo(START.plusSeconds(600));
        assertThat(slow.instant()).isEqualTo(START.plusSeconds(5));
        assertThat(stopped.instant()).isEqualTo(START);
    }

    @Test
    @DisplayName("two clocks with the same values read the same time when started at different moments")
    void twoClocksWithTheSameValuesReadTheSameTimeWhenStartedAtDifferentMoments() {
        ScaledVenueClock first = new ScaledVenueClock(START, ANCHOR, 4.0, real::get);
        real.addAndGet(7_000); // the second process starts seven seconds later
        ScaledVenueClock second = new ScaledVenueClock(START, ANCHOR, 4.0, real::get);

        real.addAndGet(3_000);

        assertThat(second.millis()).isEqualTo(first.millis());
        assertThat(first.instant()).isEqualTo(START.plusSeconds(40));
    }

    @Test
    @DisplayName("real waits are shorter on a fast clock and endless on a stopped one")
    void realWaitsAreShorterOnAFastClockAndEndlessOnAStoppedOne() {
        ScaledVenueClock fast = new ScaledVenueClock(START, ANCHOR, 10.0, real::get);
        ScaledVenueClock stopped = new ScaledVenueClock(START, ANCHOR, 0.0, real::get);
        long inOneMinute = START.plusSeconds(60).toEpochMilli();

        assertThat(fast.realNanosUntil(inOneMinute)).isEqualTo(Duration.ofSeconds(6).toNanos());
        assertThat(fast.toRealNanos(Duration.ofSeconds(30).toNanos())).isEqualTo(Duration.ofSeconds(3).toNanos());
        assertThat(fast.realNanosUntil(START.minusSeconds(1).toEpochMilli())).as("already passed").isZero();
        assertThat(stopped.realNanosUntil(inOneMinute)).isEqualTo(Long.MAX_VALUE);
        assertThat(VenueClock.SYSTEM.toRealNanos(1_234L)).isEqualTo(1_234L);
    }

    @Test
    @DisplayName("advance set time and set rate move the clock and tell the listeners")
    void advanceSetTimeAndSetRateMoveTheClockAndTellTheListeners() {
        ScaledVenueClock clock = new ScaledVenueClock(START, ANCHOR, 1.0, real::get);
        AtomicInteger adjusted = new AtomicInteger();
        clock.onAdjust(adjusted::incrementAndGet);
        real.addAndGet(1_000);

        clock.advance(Duration.ofHours(2));
        assertThat(clock.instant()).isEqualTo(START.plusSeconds(1).plus(Duration.ofHours(2)));

        clock.setRate(3.0);
        assertThat(clock.instant()).as("a change of speed keeps the reading")
                .isEqualTo(START.plusSeconds(1).plus(Duration.ofHours(2)));
        real.addAndGet(1_000);
        assertThat(clock.instant()).isEqualTo(START.plusSeconds(4).plus(Duration.ofHours(2)));

        Instant noon = Instant.parse("2026-03-01T12:00:00Z");
        clock.setTime(noon);
        real.addAndGet(2_000);
        assertThat(clock.instant()).isEqualTo(noon.plusSeconds(6));
        assertThat(adjusted).hasValue(3);
    }

    @Test
    @DisplayName("reset undoes every adjustment")
    void resetUndoesEveryAdjustment() {
        ScaledVenueClock clock = new ScaledVenueClock(START, ANCHOR, 2.0, real::get);
        AtomicInteger adjusted = new AtomicInteger();
        clock.onAdjust(adjusted::incrementAndGet);
        clock.advance(Duration.ofDays(3));
        clock.setRate(0.0);
        real.addAndGet(5_000);

        clock.reset();

        assertThat(clock.instant()).as("as if never moved").isEqualTo(START.plusSeconds(10));
        assertThat(clock.rate()).isEqualTo(2.0);
        assertThat(adjusted).hasValue(3);
    }

    @Test
    @DisplayName("the java time view reads the venue clock")
    void theJavaTimeViewReadsTheVenueClock() {
        ScaledVenueClock clock = new ScaledVenueClock(START, ANCHOR, 1.0, real::get);

        java.time.Clock view = clock.asClock(ZoneOffset.UTC);

        assertThat(view.instant()).isEqualTo(START);
        assertThat(view.getZone()).isEqualTo(ZoneOffset.UTC);
        assertThat(view.withZone(ZoneOffset.ofHours(2)).millis()).isEqualTo(START.toEpochMilli());
    }

    @Test
    @DisplayName("a negative or non finite rate is refused")
    void aNegativeOrNonFiniteRateIsRefused() {
        assertThatThrownBy(() -> new ScaledVenueClock(START, ANCHOR, -1.0, real::get))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScaledVenueClock(START, ANCHOR, Double.NaN, real::get))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("offset from now starts that far from the system clock")
    void offsetFromNowStartsThatFarFromTheSystemClock() {
        ScaledVenueClock clock = ScaledVenueClock.offsetFromNow(Duration.ofDays(-3), 1.0);

        long expected = System.currentTimeMillis() - Duration.ofDays(3).toMillis();
        assertThat(clock.millis()).isBetween(expected - 2_000, expected + 2_000);
    }
}
