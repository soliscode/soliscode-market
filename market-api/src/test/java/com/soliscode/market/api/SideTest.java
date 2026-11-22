/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SideTest {

    @Test
    @DisplayName("should have correct wire value for buy")
    void shouldHaveCorrectWireValueForBuy() {
        assertThat(Side.BUY.wireValue()).isEqualTo(0);
    }

    @Test
    @DisplayName("should have correct wire value for sell")
    void shouldHaveCorrectWireValueForSell() {
        assertThat(Side.SELL.wireValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("should have exactly two values")
    void shouldHaveExactlyTwoValues() {
        assertThat(Side.values()).hasSize(2);
    }

    @Test
    @DisplayName("should be retrievable by ordinal")
    void shouldBeRetrievableByOrdinal() {
        assertThat(Side.values()[0]).isEqualTo(Side.BUY);
        assertThat(Side.values()[1]).isEqualTo(Side.SELL);
    }
}
