/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0483 (Feature 040 §6.5): `ContractMultiplier (231)` read as a decimal number and compared with the
/// instrument's multiplier, over the whole positive `long` range.
@Tag("unit")
class ContractMultiplierFieldTest {

    @ParameterizedTest
    @ValueSource(strings = {"1", "50", "50.0", "050.00", "0.5", "12345678901234567890"})
    @DisplayName("digits, with at most one point between digits, up to 20 characters, are readable")
    void decimalNumbersAreReadable(final String raw) {
        assertThat(ContractMultiplierField.readable(raw)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-1", "+1", "5e1", ".5", "5.", ".", "1.2.3", "x", "123456789012345678901"})
    @DisplayName("a sign, an exponent, a lone or end point, an empty value or 21 characters are not")
    void otherValuesAreNotReadable(final String raw) {
        assertThat(ContractMultiplierField.readable(raw)).isFalse();
    }

    @Test
    @DisplayName("a value is the multiplier when its integer part is and its fraction is all zeros")
    void aValueIsTheMultiplierWhenItsIntegerPartIs() {
        assertThat(ContractMultiplierField.equalsMultiplier("50", 50L)).isTrue();
        assertThat(ContractMultiplierField.equalsMultiplier("050.000", 50L)).isTrue();
        assertThat(ContractMultiplierField.equalsMultiplier("0.0", 1L)).isFalse();
        assertThat(ContractMultiplierField.equalsMultiplier("1.0", 1L)).isTrue();
        assertThat(ContractMultiplierField.equalsMultiplier("50.01", 50L)).isFalse();
        assertThat(ContractMultiplierField.equalsMultiplier("0.5", 1L)).isFalse();
        assertThat(ContractMultiplierField.equalsMultiplier("500", 50L)).isFalse();
    }

    @Test
    @DisplayName("a 19-digit multiplier is compared exactly, and one beyond a long matches nothing")
    void theWholeLongRangeIsCompared() {
        assertThat(ContractMultiplierField.equalsMultiplier("1000000000000000000", 1_000_000_000_000_000_000L))
                .isTrue();
        assertThat(ContractMultiplierField.equalsMultiplier("9223372036854775807", Long.MAX_VALUE)).isTrue();
        assertThat(ContractMultiplierField.equalsMultiplier("9223372036854775808", Long.MAX_VALUE)).isFalse();
        assertThat(ContractMultiplierField.equalsMultiplier("99999999999999999999", Long.MAX_VALUE)).isFalse();
    }
}
