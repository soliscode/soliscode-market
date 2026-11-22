/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// AC-RL-19 through AC-RL-24, AC-RL-28: order-to-trade ratio monitor.
@Tag("unit")
class OrderToTradeMonitorTest {

    @Test
    @DisplayName("should return zero when both zero")
    void shouldReturnZeroWhenBothZero() {
        // Fresh monitor with no activity returns 0.0 (zero orders, zero trades)
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(5);
        assertThat(monitor.currentRatio()).isEqualTo(0.0);
    }

    @Test
    @DisplayName("should return infinity when orders but no trades")
    void shouldReturnInfinityWhenOrdersButNoTrades() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(5);
        monitor.recordOrder();
        monitor.recordOrder();
        assertThat(monitor.currentRatio()).isEqualTo(Double.POSITIVE_INFINITY);
    }

    @Test
    @DisplayName("should compute correct ratio")
    void shouldComputeCorrectRatio() {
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
    @DisplayName("should accumulate in same slot")
    void shouldAccumulateInSameSlot() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(300);
        monitor.recordOrder();
        monitor.recordOrder();
        monitor.recordOrder();
        monitor.recordTrade();
        // 3 orders / 1 trade = 3.0
        assertThat(monitor.currentRatio()).isEqualTo(3.0);
    }

    @Test
    @DisplayName("should increment orders and trades")
    void shouldIncrementOrdersAndTrades() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(300);
        monitor.recordOrder();
        monitor.recordTrade();
        assertThat(monitor.currentRatio()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("should reject window less than one")
    void shouldRejectWindowLessThanOne() {
        assertThatThrownBy(() -> new OrderToTradeMonitor(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should handle single slot window")
    void shouldHandleSingleSlotWindow() {
        OrderToTradeMonitor monitor = new OrderToTradeMonitor(1);
        monitor.recordOrder();
        monitor.recordTrade();
        assertThat(monitor.currentRatio()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("should return correct ratio after multiple interactions")
    void shouldReturnCorrectRatioAfterMultipleInteractions() {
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
