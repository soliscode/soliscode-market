/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class HandoffResultTest {

    @Test
    @DisplayName("should have three values")
    void shouldHaveThreeValues() {
        assertThat(HandoffResult.values()).hasSize(3);
    }

    @Test
    @DisplayName("should contain expected values")
    void shouldContainExpectedValues() {
        assertThat(HandoffResult.valueOf("OK")).isEqualTo(HandoffResult.OK);
        assertThat(HandoffResult.valueOf("LAG_TOO_HIGH")).isEqualTo(HandoffResult.LAG_TOO_HIGH);
        assertThat(HandoffResult.valueOf("NOT_PRIMARY")).isEqualTo(HandoffResult.NOT_PRIMARY);
    }
}
