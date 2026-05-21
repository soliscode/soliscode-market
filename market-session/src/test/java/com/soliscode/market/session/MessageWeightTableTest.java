package com.soliscode.market.session;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// AC-RL-05, AC-RL-06, AC-RL-07, AC-RL-08: message weight table lookup.
@Tag("unit")
class MessageWeightTableTest {

    @Test
    void should_returnConfiguredWeight_forNewOrderSingle() {
        MessageWeightTable table = MessageWeightTable.of(2.0, 0.5, 1.5, 1.0, 1.0, 1.0, 1.0);
        assertThat(table.weightFor("D")).isEqualTo(2.0);
    }

    @Test
    void should_returnConfiguredWeight_forCancel() {
        MessageWeightTable table = MessageWeightTable.of(1.0, 0.5, 1.0, 1.0, 1.0, 1.0, 1.0);
        assertThat(table.weightFor("F")).isEqualTo(0.5);
    }

    @Test
    void should_returnConfiguredWeight_forCancelReplace() {
        MessageWeightTable table = MessageWeightTable.of(1.0, 1.0, 1.5, 1.0, 1.0, 1.0, 1.0);
        assertThat(table.weightFor("G")).isEqualTo(1.5);
    }

    @Test
    void should_returnZero_forUnknownMsgType() {
        MessageWeightTable table = MessageWeightTable.allOnes();
        assertThat(table.weightFor("X")).isEqualTo(0.0);
    }

    @Test
    void should_returnOne_forAllTypes_whenAllOnes() {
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
    void should_returnCorrectWeightsFromConfig() {
        MessageWeightTable table = MessageWeightTable.of(1.0, 0.0, 1.0, 0.5, 0.5, 0.5, 0.0);
        assertThat(table.weightFor("F")).isEqualTo(0.0);
        assertThat(table.weightFor("Z")).isEqualTo(0.0);
        assertThat(table.weightFor("R")).isEqualTo(0.5);
    }
}
