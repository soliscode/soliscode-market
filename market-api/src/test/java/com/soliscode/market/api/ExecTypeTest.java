/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class ExecTypeTest {

    @Test
    @DisplayName("should have correct wire value for new")
    void shouldHaveCorrectWireValueForNew() {
        assertThat(ExecType.NEW.wireValue()).isEqualTo(0);
    }

    @Test
    @DisplayName("should have correct wire value for partial fill")
    void shouldHaveCorrectWireValueForPartialFill() {
        assertThat(ExecType.PARTIAL_FILL.wireValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("should have correct wire value for fill")
    void shouldHaveCorrectWireValueForFill() {
        assertThat(ExecType.FILL.wireValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("should have correct wire value for cancelled")
    void shouldHaveCorrectWireValueForCancelled() {
        // SBE wire value is 3, not FIX '4'
        assertThat(ExecType.CANCELLED.wireValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("should have correct wire value for rejected")
    void shouldHaveCorrectWireValueForRejected() {
        // SBE wire value is 4, not FIX '8'
        assertThat(ExecType.REJECTED.wireValue()).isEqualTo(4);
    }

    @Test
    @DisplayName("should have correct wire value for replace")
    void shouldHaveCorrectWireValueForReplace() {
        assertThat(ExecType.REPLACE.wireValue()).isEqualTo(5);
    }

    @Test
    @DisplayName("should have correct wire value for expired")
    void shouldHaveCorrectWireValueForExpired() {
        assertThat(ExecType.EXPIRED.wireValue()).isEqualTo(6);
    }

    @Test
    @DisplayName("should have no duplicate wire values")
    void shouldHaveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(ExecType.values())
                .map(ExecType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(ExecType.values().length);
    }
}
