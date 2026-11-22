/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/// Unit tests for [AuctionUncrossDeadlineCalculator].
///
/// Asserts that the calculator returns deadlines that are:
/// (a) in the future when the target time is later today,
/// (b) tomorrow when the target time has already passed,
/// (c) correctly zoned (the target wall-clock time is interpreted in the
///     supplied [ZoneId], not UTC),
/// (d) correct across midnight rollover.
final class AuctionUncrossDeadlineCalculatorTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");

    @Test
    @DisplayName("should return today deadline when target time after now")
    void shouldReturnTodayDeadlineWhenTargetTimeAfterNow() {
        // Now: 2026-05-04 09:00:00 ET. Target: 09:30:30 (later today).
        Instant now = ZonedDateTime.of(2026, 5, 4, 9, 0, 0, 0, NY).toInstant();
        Clock clock = Clock.fixed(now, NY);
        AuctionUncrossDeadlineCalculator calc =
                new AuctionUncrossDeadlineCalculator(NY, clock);

        long start = System.nanoTime();
        long deadline = calc.nextOpeningUncrossNanos(LocalTime.of(9, 30, 30));
        long delta = deadline - start;

        // Wall-clock delta ≈ 30 minutes 30 seconds = 1830 seconds.
        long expectedNanos = 1830L * 1_000_000_000L;
        assertTrue(delta >= expectedNanos - 100_000_000L,
                "deadline should be >= ~1830s in the future, got " + delta + "ns");
        assertTrue(delta <= expectedNanos + 100_000_000L,
                "deadline should be <= ~1830s in the future, got " + delta + "ns");
    }

    @Test
    @DisplayName("should return tomorrow deadline when target time before now")
    void shouldReturnTomorrowDeadlineWhenTargetTimeBeforeNow() {
        // Now: 2026-05-04 17:00:00 ET. Target: 09:30:00 (already passed today).
        Instant now = ZonedDateTime.of(2026, 5, 4, 17, 0, 0, 0, NY).toInstant();
        Clock clock = Clock.fixed(now, NY);
        AuctionUncrossDeadlineCalculator calc =
                new AuctionUncrossDeadlineCalculator(NY, clock);

        long start = System.nanoTime();
        long deadline = calc.nextOpeningUncrossNanos(LocalTime.of(9, 30, 0));
        long delta = deadline - start;

        // Wall-clock delta = 16h30m to next day 09:30 = 59400s.
        long expectedNanos = 59400L * 1_000_000_000L;
        assertTrue(delta >= expectedNanos - 100_000_000L,
                "tomorrow deadline expected (~59400s), got " + delta + "ns");
        assertTrue(delta <= expectedNanos + 100_000_000L,
                "tomorrow deadline expected (~59400s), got " + delta + "ns");
    }

    @Test
    @DisplayName("should handle zone id correctly")
    void shouldHandleZoneIdCorrectly() {
        // Now: 2026-05-04 14:00:00 UTC = 10:00 ET.
        // Target: 11:00 ET = 15:00 UTC. Delta = 1 hour.
        Instant now = ZonedDateTime.of(2026, 5, 4, 14, 0, 0, 0, ZoneId.of("UTC")).toInstant();
        Clock clock = Clock.fixed(now, ZoneId.of("UTC"));
        AuctionUncrossDeadlineCalculator calc =
                new AuctionUncrossDeadlineCalculator(NY, clock);

        long start = System.nanoTime();
        long deadline = calc.nextDeadlineNanos(LocalTime.of(11, 0));
        long delta = deadline - start;

        long expectedNanos = 3600L * 1_000_000_000L;
        assertTrue(delta >= expectedNanos - 100_000_000L,
                "expected ~3600s delta, got " + delta + "ns");
        assertTrue(delta <= expectedNanos + 100_000_000L,
                "expected ~3600s delta, got " + delta + "ns");
    }

    @Test
    @DisplayName("should handle midnight rollover")
    void shouldHandleMidnightRollover() {
        // Now: 2026-05-04 23:55:00 ET. Target: 00:30 (next day, 35 min away).
        Instant now = ZonedDateTime.of(2026, 5, 4, 23, 55, 0, 0, NY).toInstant();
        Clock clock = Clock.fixed(now, NY);
        AuctionUncrossDeadlineCalculator calc =
                new AuctionUncrossDeadlineCalculator(NY, clock);

        long start = System.nanoTime();
        long deadline = calc.nextDeadlineNanos(LocalTime.of(0, 30));
        long delta = deadline - start;

        long expectedNanos = 35L * 60L * 1_000_000_000L;
        assertTrue(delta >= expectedNanos - 100_000_000L,
                "expected ~2100s delta across midnight, got " + delta + "ns");
        assertTrue(delta <= expectedNanos + 100_000_000L,
                "expected ~2100s delta across midnight, got " + delta + "ns");
    }
}
