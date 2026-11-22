/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.LauncherSessionListener;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0224 — the suspension arithmetic of [MachineSuspendGuard], its halt decision (T-0381), and its
/// registration.
class MachineSuspendGuardTest {

    @Test
    @DisplayName("clocks that move together are not a suspension")
    void clocksThatMoveTogetherAreNotASuspension() {
        // A late wake-up delays both clocks alike.
        assertThat(MachineSuspendGuard.suspendedMillis(1_000L, TimeUnit.MILLISECONDS.toNanos(1_000L))).isZero();
        assertThat(MachineSuspendGuard.suspendedMillis(9_000L, TimeUnit.MILLISECONDS.toNanos(9_000L))).isZero();
    }

    @Test
    @DisplayName("wall clock time the monotonic clock did not see is the suspension")
    void wallClockTimeTheMonotonicClockDidNotSeeIsTheSuspension() {
        // 2026-10-07: the wall clock moved 402 s further than the monotonic clock.
        assertThat(MachineSuspendGuard.suspendedMillis(403_000L, TimeUnit.MILLISECONDS.toNanos(1_000L)))
                .isEqualTo(402_000L)
                .isGreaterThanOrEqualTo(MachineSuspendGuard.REPORT_THRESHOLD_MILLIS);
    }

    @Test
    @DisplayName("a wall clock set backwards is not negative")
    void aWallClockSetBackwardsIsNotNegative() {
        assertThat(MachineSuspendGuard.suspendedMillis(-5_000L, TimeUnit.MILLISECONDS.toNanos(1_000L))).isZero();
    }

    @Test
    @DisplayName("a suspension as long as the halt limit stops the fork and a shorter one does not")
    void aSuspensionAsLongAsTheHaltLimitStopsTheForkAndAShorterOneDoesNot() {
        long limit = TimeUnit.SECONDS.toMillis(MachineSuspendGuard.DEFAULT_HALT_SECONDS);
        assertThat(MachineSuspendGuard.halts(limit - 1, limit)).isFalse();
        assertThat(MachineSuspendGuard.halts(limit, limit)).isTrue();
        // 2026-11-10: a lid-close sleep of 347 s.
        assertThat(MachineSuspendGuard.halts(347_000L, limit)).isTrue();
        // Reported, but not stopped: below the limit.
        assertThat(MachineSuspendGuard.halts(MachineSuspendGuard.REPORT_THRESHOLD_MILLIS, limit)).isFalse();
    }

    @Test
    @DisplayName("a halt limit of zero never stops the fork")
    void aHaltLimitOfZeroNeverStopsTheFork() {
        assertThat(MachineSuspendGuard.halts(3_600_000L, 0L)).isFalse();
    }

    @Test
    @DisplayName("the halt limit is the property when it is zero or more and the default otherwise")
    void theHaltLimitIsThePropertyWhenItIsZeroOrMoreAndTheDefaultOtherwise() {
        assertThat(MachineSuspendGuard.haltSeconds("30")).isEqualTo(30L);
        assertThat(MachineSuspendGuard.haltSeconds(" 0 ")).isZero();
        assertThat(MachineSuspendGuard.haltSeconds(null)).isEqualTo(MachineSuspendGuard.DEFAULT_HALT_SECONDS);
        assertThat(MachineSuspendGuard.haltSeconds("")).isEqualTo(MachineSuspendGuard.DEFAULT_HALT_SECONDS);
        assertThat(MachineSuspendGuard.haltSeconds("-1")).isEqualTo(MachineSuspendGuard.DEFAULT_HALT_SECONDS);
        assertThat(MachineSuspendGuard.haltSeconds("ten")).isEqualTo(MachineSuspendGuard.DEFAULT_HALT_SECONDS);
    }

    @Test
    void macIsRecognisedByItsOsName() {
        assertThat(MachineSuspendGuard.isMac("Mac OS X")).isTrue();
        assertThat(MachineSuspendGuard.isMac("Linux")).isFalse();
    }

    @Test
    void theGuardIsRegisteredWithTheJUnitPlatform() {
        assertThat(ServiceLoader.load(LauncherSessionListener.class).stream()
                .map(ServiceLoader.Provider::type))
                .as("META-INF/services/org.junit.platform.launcher.LauncherSessionListener")
                .contains(MachineSuspendGuard.class);
    }
}
