/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class AdminCorrelationIdGeneratorTest {

    @Test
    @DisplayName("should start at one")
    void shouldStartAtOne() {
        AdminCorrelationIdGenerator gen = new AdminCorrelationIdGenerator();
        assertThat(gen.next()).isEqualTo(1L);
    }

    @Test
    @DisplayName("should increment monotonically")
    void shouldIncrementMonotonically() {
        AdminCorrelationIdGenerator gen = new AdminCorrelationIdGenerator();
        long prev = gen.next();
        for (int i = 0; i < 100; i++) {
            long next = gen.next();
            assertThat(next).isGreaterThan(prev);
            prev = next;
        }
    }

    @Test
    @DisplayName("should never repeat in sequence")
    void shouldNeverRepeatInSequence() {
        AdminCorrelationIdGenerator gen = new AdminCorrelationIdGenerator();
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            assertThat(seen.add(gen.next())).isTrue();
        }
    }
}
