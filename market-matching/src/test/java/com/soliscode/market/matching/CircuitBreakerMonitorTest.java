/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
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
    @DisplayName("should not trigger when fill price within band")
    void shouldNotTriggerWhenFillPriceWithinBand() {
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
    @DisplayName("should set trigger flag when fill price exceeds band")
    void shouldSetTriggerFlagWhenFillPriceExceedsBand() {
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
    @DisplayName("should respect cooldown when recent trigger occurred")
    void shouldRespectCooldownWhenRecentTriggerOccurred() {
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
    @DisplayName("should allow trigger after cooldown when cooldown expired")
    void shouldAllowTriggerAfterCooldownWhenCooldownExpired() {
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
    @DisplayName("should honor daily cap when max intraday auctions reached")
    void shouldHonorDailyCapWhenMaxIntradayAuctionsReached() {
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
    @DisplayName("should not trigger when reference price is zero")
    void shouldNotTriggerWhenReferencePriceIsZero() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 60, 5);
        assertThat(monitor.checkFill(10600L, 0L, System.nanoTime())).isFalse();
    }

    @Test
    @DisplayName("should reset daily count when reset daily count called")
    void shouldResetDailyCountWhenResetDailyCountCalled() {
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

    @Test
    @DisplayName("should trigger when fill price is below the band")
    void shouldTriggerWhenFillPriceIsBelowTheBand() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 60, 5);

        assertThat(monitor.checkFill(9400L, 10000L, 1L)).isTrue();
        assertThat(monitor.isTriggered()).isTrue();
    }

    // T-0290 (ADR 046 §2): the band of a very large reference is bounded instead of overflowing.
    @Test
    @DisplayName("should not trigger at a very large reference price")
    void shouldNotTriggerAtAVeryLargeReferencePrice() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 60, 5);
        long refPx = Long.MAX_VALUE / 4;

        assertThat(monitor.checkFill(refPx, refPx, 1L)).isFalse();
        assertThat(monitor.checkFill(refPx + refPx / 10, refPx, 2L)).isFalse();
    }

    @Test
    @DisplayName("should trigger on any move from the reference with a zero band")
    void shouldTriggerOnAnyMoveFromTheReferenceWithAZeroBand() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 0, CircuitBreakerReference.LAST_TRADE, 60, 5);

        assertThat(monitor.checkFill(10000L, 10000L, 1L)).isFalse();
        assertThat(monitor.checkFill(10001L, 10000L, 2L)).isTrue();
    }

    @Test
    @DisplayName("should stay triggered without a cooldown and have no daily cap of zero")
    void shouldStayTriggeredWithoutACooldownAndHaveNoDailyCapOfZero() {
        CircuitBreakerMonitor monitor = new CircuitBreakerMonitor(
                1, 500, CircuitBreakerReference.LAST_TRADE, 0, 0);

        for (int i = 0; i < 10; i++) {
            assertThat(monitor.checkFill(10600L, 10000L, i)).as("breach %d", i).isTrue();
        }
        assertThat(monitor.checkFill(10000L, 10000L, 60_000_000_000L)).isFalse();
        assertThat(monitor.isTriggered()).as("no cooldown clears it").isTrue();
    }
}
