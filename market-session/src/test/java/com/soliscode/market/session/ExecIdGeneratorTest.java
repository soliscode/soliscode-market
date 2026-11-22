/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExecIdGeneratorTest {

    @Test
    @DisplayName("should return monotonically increasing ids")
    void shouldReturnMonotonicallyIncreasingIds() {
        ExecIdGenerator gen = new ExecIdGenerator(0L);
        long prev = Long.parseLong(gen.next());
        for (int i = 0; i < 100; i++) {
            long next = Long.parseLong(gen.next());
            assertThat(next).isGreaterThan(prev);
            prev = next;
        }
    }

    @Test
    @DisplayName("should never repeat in sequence")
    void shouldNeverRepeatInSequence() {
        ExecIdGenerator gen = new ExecIdGenerator(0L);
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String id = gen.next();
            assertThat(seen.add(id)).isTrue();
        }
    }

    @Test
    @DisplayName("should return decimal string format")
    void shouldReturnDecimalStringFormat() {
        ExecIdGenerator gen = new ExecIdGenerator(0L);
        String id = gen.next();
        assertThat(id).matches("\\d+");
    }

    @Test
    @DisplayName("should start from initial value plus one")
    void shouldStartFromInitialValuePlusOne() {
        ExecIdGenerator gen = new ExecIdGenerator(100L);
        assertThat(gen.next()).isEqualTo("101");
    }
}
