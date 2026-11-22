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
class RequesterControlledStrategyTest {

    @Test
    @DisplayName("should never close on quote receipt")
    void shouldNeverCloseOnQuoteReceipt() {
        RequesterControlledStrategy strategy = new RequesterControlledStrategy(120);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 10)).isFalse();
    }

    @Test
    @DisplayName("should set max timer deadline on rfq opened")
    void shouldSetMaxTimerDeadlineOnRfqOpened() {
        RequesterControlledStrategy strategy = new RequesterControlledStrategy(120);
        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();
        assertThat(deadline).isBetween(before + 120_000, after + 120_000);
    }
}
