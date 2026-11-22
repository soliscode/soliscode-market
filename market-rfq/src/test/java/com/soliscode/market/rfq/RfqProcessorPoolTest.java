/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@Tag("unit")
class RfqProcessorPoolTest {

    private static final int MAX_RFQS = 4;

    private RfqProcessorPool pool;

    @BeforeEach
    void setUp() {
        pool = new RfqProcessorPool(MAX_RFQS, 10, new QuoteTypeEnforcer(false, 1));
    }

    @Test
    @DisplayName("should have full available when fresh pool")
    void shouldHaveFullAvailableWhenFreshPool() {
        assertThat(pool.available()).isEqualTo(MAX_RFQS);
    }

    @Test
    @DisplayName("should return processor when claim called")
    void shouldReturnProcessorWhenClaimCalled() {
        RfqProcessor processor = pool.claim();
        assertThat(processor).isNotNull();
    }

    @Test
    @DisplayName("should decrement available when claim called")
    void shouldDecrementAvailableWhenClaimCalled() {
        pool.claim();
        assertThat(pool.available()).isEqualTo(MAX_RFQS - 1);
    }

    @Test
    @DisplayName("should return null when pool exhausted")
    void shouldReturnNullWhenPoolExhausted() {
        for (int i = 0; i < MAX_RFQS; i++) {
            pool.claim();
        }
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should increment available when release called")
    void shouldIncrementAvailableWhenReleaseCalled() {
        RfqProcessor p = pool.claim();
        assertNotNull(p);
        int before = pool.available();
        pool.release(p);
        assertThat(pool.available()).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("should allow claim after release when pool was exhausted")
    void shouldAllowClaimAfterReleaseWhenPoolWasExhausted() {
        RfqProcessor p = pool.claim();
        assertNotNull(p);

        for (int i = 1; i < MAX_RFQS; i++) {
            pool.claim(); // drain rest
        }
        assertThat(pool.claim()).isNull();

        pool.release(p);
        assertThat(pool.claim()).isNotNull();
    }

    @Test
    @DisplayName("should return all processors to pool when all released")
    void shouldReturnAllProcessorsToPoolWhenAllReleased() {
        RfqProcessor[] claimed = new RfqProcessor[MAX_RFQS];
        for (int i = 0; i < MAX_RFQS; i++) {
            claimed[i] = pool.claim();
        }
        for (final RfqProcessor p : claimed) {
            pool.release(p);
        }
        assertThat(pool.available()).isEqualTo(MAX_RFQS);
    }
}
