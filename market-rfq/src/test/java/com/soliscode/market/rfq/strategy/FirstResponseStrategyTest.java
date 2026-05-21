package com.soliscode.market.rfq.strategy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FirstResponseStrategyTest {

    @Test
    void should_closeOnFirstQuote() {
        FirstResponseStrategy strategy = new FirstResponseStrategy(30);
        assertThat(strategy.onQuoteReceived(1L, 1)).isTrue();
    }

    @Test
    void should_closeOnAnyQuoteCount() {
        FirstResponseStrategy strategy = new FirstResponseStrategy(30);
        assertThat(strategy.onQuoteReceived(1L, 5)).isTrue();
    }

    @Test
    void should_setMaxTimerDeadline_onRfqOpened() {
        FirstResponseStrategy strategy = new FirstResponseStrategy(60);
        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();
        assertThat(deadline).isBetween(before + 60_000, after + 60_000);
    }
}
