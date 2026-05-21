package com.soliscode.market.rfq.strategy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class MinDealerWindowStrategyTest {

    @Test
    void should_closeWindow_whenMinDealerCountReached() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 30);
        assertThat(strategy.onQuoteReceived(1L, 2)).isTrue();
    }

    @Test
    void should_notCloseWindow_whenBelowMinDealerCount() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(3, 30);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 2)).isFalse();
    }

    @Test
    void should_returnTimerDeadline_onRfqOpened() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 60);
        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();
        assertThat(deadline).isBetween(before + 60_000, after + 60_000);
    }

    @Test
    void should_closeWindow_whenQuoteCountExceedsMin() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 30);
        assertThat(strategy.onQuoteReceived(1L, 5)).isTrue();
    }

    @Test
    void should_notCloseOnSingleQuote_whenMinIsTwo() {
        MinDealerWindowStrategy strategy = new MinDealerWindowStrategy(2, 30);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
    }
}
