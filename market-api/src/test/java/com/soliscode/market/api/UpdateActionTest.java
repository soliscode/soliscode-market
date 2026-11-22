/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `UpdateAction` FIX wire-value mapping (Feature 026, Rule IMD-05).
@Tag("unit")
class UpdateActionTest {

    @Test
    @DisplayName("should return fix wire value for each action")
    void shouldReturnFixWireValueForEachAction() {
        assertThat(UpdateAction.ADD.fixWireValue()).isEqualTo(0);
        assertThat(UpdateAction.MODIFY.fixWireValue()).isEqualTo(1);
        assertThat(UpdateAction.DELETE.fixWireValue()).isEqualTo(2);
    }

    @Test
    @DisplayName("should resolve from fix wire value for valid input")
    void shouldResolveFromFixWireValueForValidInput() {
        assertThat(UpdateAction.fromFixWireValue(0)).isEqualTo(UpdateAction.ADD);
        assertThat(UpdateAction.fromFixWireValue(1)).isEqualTo(UpdateAction.MODIFY);
        assertThat(UpdateAction.fromFixWireValue(2)).isEqualTo(UpdateAction.DELETE);
    }

    @Test
    @DisplayName("should throw on from fix wire value for invalid input")
    void shouldThrowOnFromFixWireValueForInvalidInput() {
        assertThatThrownBy(() -> UpdateAction.fromFixWireValue(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> UpdateAction.fromFixWireValue(3))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
