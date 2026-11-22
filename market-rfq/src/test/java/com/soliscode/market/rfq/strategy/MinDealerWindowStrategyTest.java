/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MinDealerWindowStrategyTest {

    @Test
    @DisplayName("should close window when min dealer count reached")
    void shouldCloseWindowWhenMinDealerCountReached() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 30);
        assertThat(strategy.onQuoteReceived(1L, 2)).isTrue();
    }

    @Test
    @DisplayName("should not close window when below min dealer count")
    void shouldNotCloseWindowWhenBelowMinDealerCount() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(3, 30);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 2)).isFalse();
    }

    @Test
    @DisplayName("should return timer deadline on rfq opened")
    void shouldReturnTimerDeadlineOnRfqOpened() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 60);
        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();
        assertThat(deadline).isBetween(before + 60_000, after + 60_000);
    }

    @Test
    @DisplayName("should close window when quote count exceeds min")
    void shouldCloseWindowWhenQuoteCountExceedsMin() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 30);
        assertThat(strategy.onQuoteReceived(1L, 5)).isTrue();
    }

    @Test
    @DisplayName("should not close on single quote when min is two")
    void shouldNotCloseOnSingleQuoteWhenMinIsTwo() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 30);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
    }
}
