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
class FirstResponseStrategyTest {

    @Test
    @DisplayName("should close on first quote")
    void shouldCloseOnFirstQuote() {
        FirstResponseStrategy strategy = new FirstResponseStrategy(30);
        assertThat(strategy.onQuoteReceived(1L, 1)).isTrue();
    }

    @Test
    @DisplayName("should close on any quote count")
    void shouldCloseOnAnyQuoteCount() {
        FirstResponseStrategy strategy = new FirstResponseStrategy(30);
        assertThat(strategy.onQuoteReceived(1L, 5)).isTrue();
    }

    @Test
    @DisplayName("should set max timer deadline on rfq opened")
    void shouldSetMaxTimerDeadlineOnRfqOpened() {
        FirstResponseStrategy strategy = new FirstResponseStrategy(60);
        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();
        assertThat(deadline).isBetween(before + 60_000, after + 60_000);
    }
}
