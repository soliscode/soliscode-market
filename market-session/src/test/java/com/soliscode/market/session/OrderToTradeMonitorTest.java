package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// AC-RL-19 through AC-RL-24, AC-RL-28: order-to-trade ratio monitor.
@Tag("unit")
class OrderToTradeMonitorTest {

    @Test
    void should_returnZero_whenBothZero() {
        // Fresh monitor with no activity returns 0.0 (zero orders, zero trades)
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(5);
        assertThat(monitor.currentRatio()).isEqualTo(0.0);
    }

    @Test
    void should_returnInfinity_whenOrdersButNoTrades() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(5);
        monitor.recordOrder();
        monitor.recordOrder();
        assertThat(monitor.currentRatio()).isEqualTo(Double.POSITIVE_INFINITY);
    }

    @Test
    void should_computeCorrectRatio() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(300);
        for (int i = 0; i < 10; i++) {
            monitor.recordOrder();
        }
        for (int i = 0; i < 2; i++) {
            monitor.recordTrade();
        }
        assertThat(monitor.currentRatio()).isEqualTo(5.0);
    }

    @Test
    void should_accumulateInSameSlot() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(300);
        monitor.recordOrder();
        monitor.recordOrder();
        monitor.recordOrder();
        monitor.recordTrade();
        // 3 orders / 1 trade = 3.0
        assertThat(monitor.currentRatio()).isEqualTo(3.0);
    }

    @Test
    void should_incrementOrdersAndTrades() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(300);
        monitor.recordOrder();
        monitor.recordTrade();
        assertThat(monitor.currentRatio()).isEqualTo(1.0);
    }

    @Test
    void should_rejectWindowLessThanOne() {
        assertThatThrownBy(() -> new OrderToTradeMonitor(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void should_handleSingleSlotWindow() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(1);
        monitor.recordOrder();
        monitor.recordTrade();
        assertThat(monitor.currentRatio()).isEqualTo(1.0);
    }

    @Test
    void should_returnCorrectRatio_afterMultipleInteractions() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(300);
        for (int i = 0; i < 100; i++) {
            monitor.recordOrder();
        }
        for (int i = 0; i < 50; i++) {
            monitor.recordTrade();
        }
        assertThat(monitor.currentRatio()).isEqualTo(2.0);
    }
}
