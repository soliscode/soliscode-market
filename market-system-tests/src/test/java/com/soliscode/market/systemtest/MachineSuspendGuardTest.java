package com.soliscode.market.systemtest;

import java.util.ServiceLoader;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.platform.launcher.LauncherSessionListener;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0224 — the suspension arithmetic of [MachineSuspendGuard], and its registration.
class MachineSuspendGuardTest {

    @Test
    void clocksThatMoveTogether_areNotASuspension() {
        // A late wake-up delays both clocks alike.
        assertThat(MachineSuspendGuard.suspendedMillis(1_000L, TimeUnit.MILLISECONDS.toNanos(1_000L))).isZero();
        assertThat(MachineSuspendGuard.suspendedMillis(9_000L, TimeUnit.MILLISECONDS.toNanos(9_000L))).isZero();
    }

    @Test
    void wallClockTimeTheMonotonicClockDidNotSee_isTheSuspension() {
        // 2026-10-07: the wall clock moved 402 s further than the monotonic clock.
        assertThat(MachineSuspendGuard.suspendedMillis(403_000L, TimeUnit.MILLISECONDS.toNanos(1_000L)))
                .isEqualTo(402_000L)
                .isGreaterThanOrEqualTo(MachineSuspendGuard.REPORT_THRESHOLD_MILLIS);
    }

    @Test
    void aWallClockSetBackwards_isNotNegative() {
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
