/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-05 to AC-RL-08, Rule RL-2: the message weight table.
@Tag("unit")
class MessageWeightTableTest {

    @Test
    @DisplayName("each order-entry type has its configured weight")
    void eachTypeHasItsWeight() {
        MessageWeightTable table = MessageWeightTable.of(2.0, 0.5, 1.5, 0.25, 3.0, 4.0, 5.0, 0.75);
        assertThat(table.weightFor("D")).isEqualTo(2.0);
        assertThat(table.weightFor("F")).isEqualTo(0.5);
        assertThat(table.weightFor("G")).isEqualTo(1.5);
        assertThat(table.weightFor("q")).isEqualTo(0.25);
        assertThat(table.weightFor("R")).isEqualTo(3.0);
        assertThat(table.weightFor("S")).isEqualTo(4.0);
        assertThat(table.weightFor("AJ")).isEqualTo(5.0);
        assertThat(table.weightFor("Z")).isEqualTo(0.75);
        assertThat(table.maxWeight()).isEqualTo(5.0);
    }

    @Test
    @DisplayName("T-0376: the counted types are those with a weight above 0, in order")
    void countedTypes() {
        assertThat(MessageWeightTable.defaults().countedTypes()).containsExactly("AJ", "D", "G", "R", "S");
        assertThat(MessageWeightTable.allOnes().countedTypes()).containsExactly("AJ", "D", "F", "G", "R", "S", "Z",
                "q");
    }

    @Test
    @DisplayName("the defaults are 0 for the cancel types and 1 for the others")
    void defaults() {
        MessageWeightTable table = MessageWeightTable.defaults();
        for (final String type : new String[] {"F", "q", "Z"}) {
            assertThat(table.weightFor(type)).as(type).isZero();
        }
        for (final String type : new String[] {"D", "G", "R", "S", "AJ"}) {
            assertThat(table.weightFor(type)).as(type).isEqualTo(1.0);
        }
    }

    @Test
    @DisplayName("every order-entry type is counted, and no other")
    void counted() {
        MessageWeightTable table = MessageWeightTable.defaults();
        for (final String type : new String[] {"D", "F", "G", "q", "R", "S", "AJ", "Z"}) {
            assertThat(table.isCounted(type)).as(type).isTrue();
        }
        for (final String type : new String[] {"A", "0", "5", "BE", "AF", "e", "x"}) {
            assertThat(table.isCounted(type)).as(type).isFalse();
            assertThat(table.weightFor(type)).as(type).isZero();
        }
    }
}
