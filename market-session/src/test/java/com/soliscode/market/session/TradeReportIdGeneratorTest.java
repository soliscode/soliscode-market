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
class TradeReportIdGeneratorTest {

    @Test
    @DisplayName("should produce monotonic ids")
    void shouldProduceMonotonicIds() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(0);
        String first = gen.next();
        String second = gen.next();
        assertThat(Long.parseLong(second)).isGreaterThan(Long.parseLong(first));
    }

    @Test
    @DisplayName("should never repeat")
    void shouldNeverRepeat() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(0);
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            assertThat(ids.add(gen.next())).isTrue();
        }
    }

    @Test
    @DisplayName("should return decimal string format")
    void shouldReturnDecimalStringFormat() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(0);
        String id = gen.next();
        assertThat(id).matches("\\d+");
    }

    @Test
    @DisplayName("should start from initial value")
    void shouldStartFromInitialValue() {
        TradeReportIdGenerator gen = new TradeReportIdGenerator(100);
        assertThat(gen.next()).isEqualTo("101");
        assertThat(gen.current()).isEqualTo(101);
    }
}
