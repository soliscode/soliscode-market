/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-01 to AC-RL-07, Rule RL-19: the weighted token bucket.
@Tag("unit")
class WeightedTokenBucketTest {

    @Test
    @DisplayName("starts full, consumes by weight, refuses short of it")
    void consumesByWeight() {
        WeightedTokenBucket b = new WeightedTokenBucket(2.0, 0.0);
        assertThat(b.tryConsume(1.0)).isTrue();
        assertThat(b.tryConsume(0.5)).isTrue();
        assertThat(b.tokens()).isEqualTo(0.5);
        assertThat(b.tryConsume(1.0)).isFalse();
        assertThat(b.tokens()).as("a refusal deducts nothing").isEqualTo(0.5);
        assertThat(b.tryConsume(0.0)).isTrue();
    }

    @Test
    @DisplayName("AC-RL-03: refills continuously over time, never above capacity")
    void refills() {
        WeightedTokenBucket b = new WeightedTokenBucket(5.0, 1000.0);
        for (int i = 0; i < 5; i++) {
            b.tryConsume(1.0);
        }
        spin(20);
        assertThat(b.tryConsume(1.0)).isTrue();
        spin(50);
        assertThat(b.tokens()).isEqualTo(5.0);
    }

    @Test
    @DisplayName("Rule RL-19: a change keeps the tokens, capped at the new capacity, and never refills")
    void changeKeepsTokens() {
        double[] capacity = {10.0};
        AtomicLong gen = new AtomicLong();
        WeightedTokenBucket b = new WeightedTokenBucket(() -> capacity[0], () -> 0.0, gen::get, System::nanoTime);
        for (int i = 0; i < 8; i++) {
            b.tryConsume(1.0);
        }
        capacity[0] = 20.0;
        gen.incrementAndGet();
        assertThat(b.capacity()).isEqualTo(20.0);
        assertThat(b.tokens()).as("not refilled by a raise").isEqualTo(2.0);
        capacity[0] = 1.0;
        gen.incrementAndGet();
        assertThat(b.tokens()).as("capped by a cut").isEqualTo(1.0);
        b.reset();
        assertThat(b.tokens()).isEqualTo(1.0);
        assertThat(b.utilizationPct()).isEqualTo(100.0);
    }

    @Test
    @DisplayName("Rule RL-19: with a refill, a raise is not a refill: the time before the change accrues at "
            + "the old cap")
    void raiseIsNotARefill() {
        double[] capacity = {10.0};
        long[] changedAt = {0L};
        AtomicLong gen = new AtomicLong();
        WeightedTokenBucket b = new WeightedTokenBucket(() -> capacity[0], () -> 100.0, gen::get,
                () -> changedAt[0]);
        spin(300); // idle and full: 10 tokens, 30 more refused by the cap
        capacity[0] = 1000.0;
        changedAt[0] = System.nanoTime();
        gen.incrementAndGet();
        assertThat(b.tokens()).as("about 10, plus the refill since the change").isLessThan(20.0)
                .isGreaterThanOrEqualTo(10.0);
        spin(100);
        assertThat(b.tokens()).as("refills at the new capacity from the change").isGreaterThan(15.0);
    }

    /// Lets `millis` pass on the monotonic clock.
    private static void spin(final long millis) {
        long until = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < until) {
            Thread.onSpinWait();
        }
    }
}
