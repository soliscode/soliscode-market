package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit test for the T-0161 generation-driven reset branch of
/// [OrderToTradeMonitor] (T-0164). Uses a mutable `LongSupplier` so the
/// reconfiguration generation can be advanced deterministically (no
/// wall-clock dependency).
@Tag("unit")
class OrderToTradeMonitorGenerationTest {

    @Test
    @DisplayName("advancing generation clears window ratio resets to zero")
    void advancingGenerationClearsWindowRatioResetsToZero() {
        AtomicLong generation = new AtomicLong(0L);
        OrderToTradeMonitor monitor =
                new OrderToTradeMonitor(300, generation::get);

        // Build up a non-trivial ratio.
        for (int i = 0; i < 10; i++) {
            monitor.recordOrder();
        }
        for (int i = 0; i < 2; i++) {
            monitor.recordTrade();
        }
        assertThat(monitor.currentRatio()).isEqualTo(5.0);

        // Operator reconfigures rate limits → generation advances.
        generation.incrementAndGet();

        // The next measurement sees a cleared window: 0 orders / 0 trades.
        assertThat(monitor.currentRatio()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("generation reset then new activity measured from clean slate")
    void generationResetThenNewActivityMeasuredFromCleanSlate() {
        AtomicLong generation = new AtomicLong(5L);
        OrderToTradeMonitor monitor =
                new OrderToTradeMonitor(300, generation::get);

        monitor.recordOrder();
        monitor.recordOrder();
        monitor.recordOrder();
        assertThat(monitor.currentRatio()).isEqualTo(Double.POSITIVE_INFINITY);

        generation.set(6L);

        // recordOrder after the bump triggers the window clear first, then
        // records into the fresh slot.
        monitor.recordOrder();
        monitor.recordTrade();
        assertThat(monitor.currentRatio()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("no generation change window persists")
    void noGenerationChangeWindowPersists() {
        AtomicLong generation = new AtomicLong(3L);
        OrderToTradeMonitor monitor =
                new OrderToTradeMonitor(300, generation::get);

        monitor.recordOrder();
        monitor.recordOrder();
        monitor.recordTrade();

        // Generation unchanged → window retained.
        assertThat(monitor.currentRatio()).isEqualTo(2.0);
    }
}
