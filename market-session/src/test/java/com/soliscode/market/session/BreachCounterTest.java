/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Rule RL-18: the rolling count of throttled messages.
@Tag("unit")
class BreachCounterTest {

    private static final long SECOND = 1_000_000_000L;

    @Test
    @DisplayName("AC-RL-54: N throttled messages in the window are allowed; the (N+1)th passes the limit")
    void limit() {
        BreachCounter c = new BreachCounter(10);
        long t = System.nanoTime();
        assertThat(c.recordAndCheck(t, true, 2, 10)).isFalse();
        assertThat(c.recordAndCheck(t, true, 2, 10)).isFalse();
        assertThat(c.recordAndCheck(t, true, 2, 10)).isTrue();
    }

    @Test
    @DisplayName("AC-RL-56: throttled messages spread over more than the window never pass the limit")
    void spread() {
        BreachCounter c = new BreachCounter(2);
        long t = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            assertThat(c.recordAndCheck(t + i * 2 * SECOND, true, 1, 2)).as("message " + i).isFalse();
        }
    }

    @Test
    @DisplayName("AC-RL-59: off, it never passes the limit; a window change keeps the recent seconds")
    void offAndResize() {
        BreachCounter c = new BreachCounter(5);
        long t = System.nanoTime();
        for (int i = 0; i < 5; i++) {
            assertThat(c.recordAndCheck(t, false, 1, 5)).isFalse();
        }
        assertThat(c.count(t)).isEqualTo(5);
        assertThat(c.recordAndCheck(t, true, 100, 3)).isFalse();
        assertThat(c.count(t)).as("the counts of the current second are kept").isEqualTo(6);
        c.clear();
        assertThat(c.count(t)).isZero();
    }
}
