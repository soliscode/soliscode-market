package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-05, AC-RL-06, AC-RL-07, AC-RL-08: message weight table lookup.
@Tag("unit")
class MessageWeightTableTest {

    @Test
    @DisplayName("should return configured weight for new order single")
    void shouldReturnConfiguredWeightForNewOrderSingle() {
        MessageWeightTable table = MessageWeightTable.of(2.0, 0.5, 1.5, 1.0, 1.0, 1.0, 1.0);
        assertThat(table.weightFor("D")).isEqualTo(2.0);
    }

    @Test
    @DisplayName("should return configured weight for cancel")
    void shouldReturnConfiguredWeightForCancel() {
        MessageWeightTable table = MessageWeightTable.of(1.0, 0.5, 1.0, 1.0, 1.0, 1.0, 1.0);
        assertThat(table.weightFor("F")).isEqualTo(0.5);
    }

    @Test
    @DisplayName("should return configured weight for cancel replace")
    void shouldReturnConfiguredWeightForCancelReplace() {
        MessageWeightTable table = MessageWeightTable.of(1.0, 1.0, 1.5, 1.0, 1.0, 1.0, 1.0);
        assertThat(table.weightFor("G")).isEqualTo(1.5);
    }

    @Test
    @DisplayName("should return zero for unknown msg type")
    void shouldReturnZeroForUnknownMsgType() {
        MessageWeightTable table = MessageWeightTable.allOnes();
        assertThat(table.weightFor("X")).isEqualTo(0.0);
    }

    @Test
    @DisplayName("should return one for all types when all ones")
    void shouldReturnOneForAllTypesWhenAllOnes() {
        MessageWeightTable table = MessageWeightTable.allOnes();
        assertThat(table.weightFor("D")).isEqualTo(1.0);
        assertThat(table.weightFor("F")).isEqualTo(1.0);
        assertThat(table.weightFor("G")).isEqualTo(1.0);
        assertThat(table.weightFor("R")).isEqualTo(1.0);
        assertThat(table.weightFor("S")).isEqualTo(1.0);
        assertThat(table.weightFor("AJ")).isEqualTo(1.0);
        assertThat(table.weightFor("Z")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("should return correct weights from config")
    void shouldReturnCorrectWeightsFromConfig() {
        MessageWeightTable table = MessageWeightTable.of(1.0, 0.0, 1.0, 0.5, 0.5, 0.5, 0.0);
        assertThat(table.weightFor("F")).isEqualTo(0.0);
        assertThat(table.weightFor("Z")).isEqualTo(0.0);
        assertThat(table.weightFor("R")).isEqualTo(0.5);
    }
}
