/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.EnumSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class FieldGroupTest {

    @Test
    @DisplayName("should have five field groups")
    void shouldHaveFiveFieldGroups() {
        assertThat(FieldGroup.values()).hasSize(5);
    }

    @Test
    @DisplayName("should contain expected values")
    void shouldContainExpectedValues() {
        assertThat(FieldGroup.valueOf("DEPTH")).isEqualTo(FieldGroup.DEPTH);
        assertThat(FieldGroup.valueOf("ORDER_COUNT")).isEqualTo(FieldGroup.ORDER_COUNT);
        assertThat(FieldGroup.valueOf("LAST_TRADE")).isEqualTo(FieldGroup.LAST_TRADE);
        assertThat(FieldGroup.valueOf("TRADING_STATUS")).isEqualTo(FieldGroup.TRADING_STATUS);
        assertThat(FieldGroup.valueOf("SESSION_STATS")).isEqualTo(FieldGroup.SESSION_STATS);
    }

    @Test
    @DisplayName("should support enum set")
    void shouldSupportEnumSet() {
        EnumSet<FieldGroup> all = EnumSet.allOf(FieldGroup.class);
        assertThat(all).hasSize(5);
        assertThat(all).contains(FieldGroup.DEPTH);
    }
}
