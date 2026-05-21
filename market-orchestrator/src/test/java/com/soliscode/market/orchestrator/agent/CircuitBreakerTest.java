package com.soliscode.market.orchestrator.agent;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [CircuitBreaker]'s sliding-window behaviour.
class CircuitBreakerTest {

    @Test
    void belowThreshold_remainsClosed() {
        CircuitBreaker b = new CircuitBreaker(3, Duration.ofMinutes(5));
        long now = System.nanoTime();
        b.recordFailureAt(now);
        b.recordFailureAt(now + 1_000_000L);
        assertThat(b.isOpen()).isFalse();
        assertThat(b.currentFailureCount()).isEqualTo(2);
    }

    @Test
    void atThreshold_opens() {
        CircuitBreaker b = new CircuitBreaker(3, Duration.ofMinutes(5));
        long now = System.nanoTime();
        b.recordFailureAt(now);
        b.recordFailureAt(now + 1_000_000L);
        boolean opened = b.recordFailureAt(now + 2_000_000L);
        assertThat(opened).isTrue();
        assertThat(b.isOpen()).isTrue();
    }

    @Test
    void failuresOutsideWindow_doNotCount() {
        long sec = 1_000_000_000L;
        Duration window = Duration.ofSeconds(5);
        CircuitBreaker b = new CircuitBreaker(3, window);

        // Use a far-future anchor so all synthetic times are "recent" relative
        // to currentFailureCount()'s real-clock eviction check below.
        long anchor = System.nanoTime() + Duration.ofHours(1).toNanos();

        // Three failures spread across 10 s — older ones drop out of the window
        b.recordFailureAt(anchor);
        b.recordFailureAt(anchor + 1 * sec);
        // 10 seconds later, the prior two are outside the 5 s window
        boolean opened = b.recordFailureAt(anchor + 10 * sec);
        assertThat(opened).as("only 1 failure inside 5 s window — should remain closed")
            .isFalse();
        assertThat(b.isOpen()).isFalse();
    }

    @Test
    void reset_closesAndClearsHistory() {
        CircuitBreaker b = new CircuitBreaker(2, Duration.ofMinutes(5));
        long now = System.nanoTime();
        b.recordFailureAt(now);
        b.recordFailureAt(now + 1_000_000L);
        assertThat(b.isOpen()).isTrue();

        b.reset();
        assertThat(b.isOpen()).isFalse();
        assertThat(b.currentFailureCount()).isEqualTo(0);

        // Post-reset, threshold logic re-applies from scratch
        b.recordFailureAt(System.nanoTime());
        assertThat(b.isOpen()).isFalse();
    }
}
