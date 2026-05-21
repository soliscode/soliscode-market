package com.soliscode.market.marketdata;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MarketDataStandbyLagMonitorTest {

    @Test
    void should_returnZeroLag_initially() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 0L, 100);
        assertThat(monitor.currentLag()).isEqualTo(0L);
    }

    @Test
    void should_computePositiveLag_whenTailAheadOfApplied() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 50L, 100);
        monitor.checkLag(30L);
        assertThat(monitor.currentLag()).isEqualTo(20L);
    }

    @Test
    void should_computeZeroLag_whenFullyCaughtUp() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 100L, 100);
        monitor.checkLag(100L);
        assertThat(monitor.currentLag()).isEqualTo(0L);
    }

    @Test
    void should_updateLag_onEachCheck() {
        long[] tail = {10L};
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> tail[0], 100);
        monitor.checkLag(5L);
        assertThat(monitor.currentLag()).isEqualTo(5L);

        tail[0] = 20L;
        monitor.checkLag(18L);
        assertThat(monitor.currentLag()).isEqualTo(2L);
    }

    @Test
    void should_notThrow_whenLagExceedsThreshold() {
        MarketDataStandbyLagMonitor monitor = new MarketDataStandbyLagMonitor(() -> 500L, 10);
        monitor.checkLag(0L);
        assertThat(monitor.currentLag()).isEqualTo(500L);
    }
}
