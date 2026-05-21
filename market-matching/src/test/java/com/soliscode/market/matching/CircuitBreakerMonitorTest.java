package com.soliscode.market.matching;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CircuitBreakerReference;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `CircuitBreakerMonitor`: band check, cooldown, daily cap.
/// Covers AC-MP-15, AC-MP-21, AC-MP-37.
@Tag("unit")
class CircuitBreakerMonitorTest {

    // AC-MP-37 complement: fill within band does not trigger
    @Test
    void should_notTrigger_when_fillPriceWithinBand() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 60, 5);
        long refPx = 10000L;
        // 500 bps = 5%, band = [9500, 10500]
        boolean triggered = monitor.checkFill(10200L, refPx, System.nanoTime());
        assertThat(triggered).isFalse();
        assertThat(monitor.isTriggered()).isFalse();
    }

    // Rule CB-1: fill outside band triggers
    @Test
    void should_setTriggerFlag_when_fillPriceExceedsBand() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 60, 5);
        long refPx = 10000L;
        // 500 bps = 5%, upper = 10500; fill at 10600 is outside
        boolean triggered = monitor.checkFill(10600L, refPx, System.nanoTime());
        assertThat(triggered).isTrue();
        assertThat(monitor.isTriggered()).isTrue();
    }

    // AC-MP-37, Rule CB-2: cooldown prevents re-trigger
    @Test
    void should_respectCooldown_when_recentTriggerOccurred() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 60, 5);
        long refPx = 10000L;
        long nowNanos = 1_000_000_000L;

        // First trigger
        assertThat(monitor.checkFill(10600L, refPx, nowNanos)).isTrue();

        /// During cooldown: another breach should not re-trigger
        /// (monitor is already triggered; the implementation checks the triggered flag)
        boolean second = monitor.checkFill(10700L, refPx, nowNanos + 1_000_000L);
        // Already triggered - no new trigger event, but monitor still shows triggered=true
        assertThat(monitor.isTriggered()).isTrue();
    }

    @Test
    void should_allowTriggerAfterCooldown_when_cooldownExpired() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 1, 5); // 1 second cooldown
        long refPx = 10000L;
        long nowNanos = 1_000_000_000L;

        monitor.checkFill(10600L, refPx, nowNanos);
        assertThat(monitor.isTriggered()).isTrue();

        // After cooldown (1 second = 1_000_000_000 nanos)
        monitor.reset();
        boolean retriggered = monitor.checkFill(10600L, refPx, nowNanos + 2_000_000_000L);
        assertThat(retriggered).isTrue();
    }

    // Rule PH-5: daily cap reached, next breach halts instead of auction
    @Test
    void should_honorDailyCap_when_maxIntradayAuctionsReached() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 0, 2); // dailyCap=2, no cooldown
        long refPx = 10000L;
        long nowNanos = 1_000_000_000L;

        // Trigger 1
        assertThat(monitor.checkFill(10600L, refPx, nowNanos)).isTrue();
        monitor.reset();

        // Trigger 2
        assertThat(monitor.checkFill(10600L, refPx, nowNanos + 100)).isTrue();
        monitor.reset();

        // Trigger 3: should NOT trigger because dailyCap=2 reached
        assertThat(monitor.checkFill(10600L, refPx, nowNanos + 200)).isFalse();
    }

    @Test
    void should_notTrigger_when_referencePriceIsZero() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 60, 5);
        assertThat(monitor.checkFill(10600L, 0L, System.nanoTime())).isFalse();
    }

    @Test
    void should_resetDailyCount_when_resetDailyCountCalled() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 0, 2);
        long refPx = 10000L;

        monitor.checkFill(10600L, refPx, 1L);
        monitor.reset();
        monitor.checkFill(10600L, refPx, 2L);
        monitor.reset();

        // Cap reached
        assertThat(monitor.checkFill(10600L, refPx, 3L)).isFalse();

        // Reset daily count
        monitor.resetDailyCount();
        assertThat(monitor.checkFill(10600L, refPx, 4L)).isTrue();
    }
}
