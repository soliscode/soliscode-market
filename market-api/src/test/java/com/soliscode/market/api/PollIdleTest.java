/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class PollIdleTest {

    private static final long PARK = 50_000L;     // 50µs base park
    private static final long MAX = 5_000_000L;   // 5ms cap
    private static final long THRESHOLD = 256L;

    @Test
    @DisplayName("new idler returns distinct instances")
    void newIdlerReturnsDistinctInstances() {
        PollIdle.Idler a = PollIdle.newIdler();
        PollIdle.Idler b = PollIdle.newIdler();
        assertThat(a).isNotNull();
        assertThat(b).isNotNull();
        assertThat(a).isNotSameAs(b);
    }

    @Test
    @DisplayName("idle does not throw on default path")
    void idleDoesNotThrowOnDefaultPath() {
        // Production defaults (PARK=false → busy-spin): exercises both branches.
        PollIdle.Idler idler = PollIdle.newIdler();
        idler.idle(3);   // work → reset
        idler.idle(0);   // idle → busy-spin
        PollIdle.idle(); // static micro-spin variant
    }

    @Test
    @DisplayName("park nanos holds base until threshold")
    void parkNanosHoldsBaseUntilThreshold() {
        assertThat(PollIdle.parkNanos(1L, PARK, MAX, THRESHOLD)).isEqualTo(PARK);
        assertThat(PollIdle.parkNanos(THRESHOLD, PARK, MAX, THRESHOLD)).isEqualTo(PARK);
    }

    @Test
    @DisplayName("park nanos ramps linearly past threshold")
    void parkNanosRampsLinearlyPastThreshold() {
        // mult = idleCount - threshold + 1, so the first step past the
        // threshold is already 2× base and grows linearly from there.
        assertThat(PollIdle.parkNanos(THRESHOLD + 1L, PARK, MAX, THRESHOLD))
                .isEqualTo(2L * PARK);
        assertThat(PollIdle.parkNanos(THRESHOLD + 2L, PARK, MAX, THRESHOLD))
                .isEqualTo(3L * PARK);
        assertThat(PollIdle.parkNanos(THRESHOLD + 9L, PARK, MAX, THRESHOLD))
                .isEqualTo(10L * PARK);
    }

    @Test
    @DisplayName("park nanos caps at max")
    void parkNanosCapsAtMax() {
        // Far past the ramp the park is pinned at the cap, never above.
        assertThat(PollIdle.parkNanos(THRESHOLD + 100_000L, PARK, MAX, THRESHOLD))
                .isEqualTo(MAX);
        assertThat(PollIdle.parkNanos(Long.MAX_VALUE / 2L, PARK, MAX, THRESHOLD))
                .isEqualTo(MAX);
    }

    @Test
    @DisplayName("park nanos disabled when max not above base")
    void parkNanosDisabledWhenMaxNotAboveBase() {
        // max.nanos == 0 (default / production): no escalation ever.
        assertThat(PollIdle.parkNanos(1_000_000L, PARK, 0L, THRESHOLD))
                .isEqualTo(PARK);
        // max <= base: also no escalation.
        assertThat(PollIdle.parkNanos(1_000_000L, PARK, PARK, THRESHOLD))
                .isEqualTo(PARK);
    }
}
