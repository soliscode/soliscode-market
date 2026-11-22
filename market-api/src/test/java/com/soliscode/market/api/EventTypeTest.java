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
class EventTypeTest {

    @Test
    @DisplayName("should have correct wire value for exec report")
    void shouldHaveCorrectWireValueForExecReport() {
        assertThat(EventType.EXEC_REPORT.wireValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("should have correct wire value for book changed")
    void shouldHaveCorrectWireValueForBookChanged() {
        assertThat(EventType.BOOK_CHANGED.wireValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("should have correct wire value for price reference")
    void shouldHaveCorrectWireValueForPriceReference() {
        assertThat(EventType.PRICE_REFERENCE.wireValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("should have correct wire value for bust correction")
    void shouldHaveCorrectWireValueForBustCorrection() {
        // Feature 022
        assertThat(EventType.BUST_CORRECTION.wireValue()).isEqualTo(4);
    }

    @Test
    @DisplayName("should have correct wire value for phase change")
    void shouldHaveCorrectWireValueForPhaseChange() {
        // Feature 016
        assertThat(EventType.PHASE_CHANGE.wireValue()).isEqualTo(5);
    }

    @Test
    @DisplayName("should have correct wire value for kill switch ack")
    void shouldHaveCorrectWireValueForKillSwitchAck() {
        // Feature 020
        assertThat(EventType.KILL_SWITCH_ACK.wireValue()).isEqualTo(6);
    }

    @Test
    @DisplayName("should have no duplicate wire values")
    void shouldHaveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(EventType.values())
                .map(EventType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(EventType.values().length);
    }
}
