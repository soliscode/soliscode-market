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
class CommandTypeTest {

    @Test
    @DisplayName("should have correct wire value for new order")
    void shouldHaveCorrectWireValueForNewOrder() {
        assertThat(CommandType.NEW_ORDER.wireValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("should have correct wire value for cancel")
    void shouldHaveCorrectWireValueForCancel() {
        assertThat(CommandType.CANCEL.wireValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("should have correct wire value for cancel replace")
    void shouldHaveCorrectWireValueForCancelReplace() {
        assertThat(CommandType.CANCEL_REPLACE.wireValue()).isEqualTo(3);
    }

    @Test
    @DisplayName("should have correct wire value for cancel all")
    void shouldHaveCorrectWireValueForCancelAll() {
        assertThat(CommandType.CANCEL_ALL.wireValue()).isEqualTo(4);
    }

    @Test
    @DisplayName("should have correct wire value for state transition")
    void shouldHaveCorrectWireValueForStateTransition() {
        assertThat(CommandType.STATE_TRANSITION.wireValue()).isEqualTo(5);
    }

    @Test
    @DisplayName("should have correct wire value for kill switch session")
    void shouldHaveCorrectWireValueForKillSwitchSession() {
        assertThat(CommandType.KILL_SWITCH_SESSION.wireValue()).isEqualTo(6);
    }

    @Test
    @DisplayName("should have correct wire value for kill switch firm")
    void shouldHaveCorrectWireValueForKillSwitchFirm() {
        assertThat(CommandType.KILL_SWITCH_FIRM.wireValue()).isEqualTo(7);
    }

    @Test
    @DisplayName("should have correct wire value for kill switch account")
    void shouldHaveCorrectWireValueForKillSwitchAccount() {
        assertThat(CommandType.KILL_SWITCH_ACCOUNT.wireValue()).isEqualTo(8);
    }

    @Test
    @DisplayName("should have correct wire value for close day")
    void shouldHaveCorrectWireValueForCloseDay() {
        assertThat(CommandType.CLOSE_DAY.wireValue()).isEqualTo(9);
    }

    @Test
    @DisplayName("should have no duplicate wire values")
    void shouldHaveNoDuplicateWireValues() {
        Set<Integer> wireValues = Arrays.stream(CommandType.values())
                .map(CommandType::wireValue)
                .collect(Collectors.toSet());
        assertThat(wireValues).hasSize(CommandType.values().length);
    }
}
