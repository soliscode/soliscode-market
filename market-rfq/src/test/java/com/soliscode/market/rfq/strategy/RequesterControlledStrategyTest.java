package com.soliscode.market.rfq.strategy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class RequesterControlledStrategyTest {

    @Test
    void should_neverCloseOnQuoteReceipt() {
        RequesterControlledStrategy strategy = new RequesterControlledStrategy(120);
        assertThat(strategy.onQuoteReceived(1L, 1)).isFalse();
        assertThat(strategy.onQuoteReceived(1L, 10)).isFalse();
    }

    @Test
    void should_setMaxTimerDeadline_onRfqOpened() {
        RequesterControlledStrategy strategy = new RequesterControlledStrategy(120);
        long before = System.currentTimeMillis();
        long deadline = strategy.onRfqOpened(1L, 1, 0);
        long after = System.currentTimeMillis();
        assertThat(deadline).isBetween(before + 120_000, after + 120_000);
    }
}
