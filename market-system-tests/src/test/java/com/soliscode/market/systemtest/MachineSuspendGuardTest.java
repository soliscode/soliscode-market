package com.soliscode.market.systemtest;

import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.LauncherSessionListener;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0224 — the suspension arithmetic of [MachineSuspendGuard], and its registration.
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
