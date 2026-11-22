/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MarketDataStandbyLagMonitorTest {

    @Test
    @DisplayName("should return zero lag initially")
    void shouldReturnZeroLagInitially() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 0L, 100);
        assertThat(monitor.currentLag()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should compute positive lag when tail ahead of applied")
    void shouldComputePositiveLagWhenTailAheadOfApplied() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 50L, 100);
        monitor.checkLag(30L);
        assertThat(monitor.currentLag()).isEqualTo(20L);
    }

    @Test
    @DisplayName("should compute zero lag when fully caught up")
    void shouldComputeZeroLagWhenFullyCaughtUp() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 100L, 100);
        monitor.checkLag(100L);
        assertThat(monitor.currentLag()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should update lag on each check")
    void shouldUpdateLagOnEachCheck() {
        long[] tail = {10L};
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> tail[0], 100);
        monitor.checkLag(5L);
        assertThat(monitor.currentLag()).isEqualTo(5L);

        tail[0] = 20L;
        monitor.checkLag(18L);
        assertThat(monitor.currentLag()).isEqualTo(2L);
    }

    @Test
    @DisplayName("should not throw when lag exceeds threshold")
    void shouldNotThrowWhenLagExceedsThreshold() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 500L, 10);
        monitor.checkLag(0L);
        assertThat(monitor.currentLag()).isEqualTo(500L);
    }
}
