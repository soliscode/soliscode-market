/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/// A projection's saved state: a row written by [StateCodec#putRow] reads back equal, every field
/// type included, and a row with a field type it does not know is refused.
@Tag("unit")
class StateCodecTest {

    @Test
    @DisplayName("a row with a field of every type reads back equal")
    void aRowWithAFieldOfEveryTypeReadsBackEqual() {
        FeedRow row = FeedRow.builder(3, 17L, 1_000L).int64("qty", 5L).float64("ratio", 0.25)
                .bool("halted", true).string("symbol", "UST10Y").build();
        byte[] state = StateCodec.writer().putRow(row).putInt(42).toByteArray();

        StateCodec in = StateCodec.reader(state);
        FeedRow read = in.getRow();
        assertThat(read).isEqualTo(row);
        assertThat(read.fields()).containsEntry("qty", 5L).containsEntry("ratio", 0.25)
                .containsEntry("halted", true).containsEntry("symbol", "UST10Y");
        assertThat(in.getInt()).as("what follows the row").isEqualTo(42);
    }

    @Test
    @DisplayName("a saved row with an unknown field type is refused")
    void aSavedRowWithAnUnknownFieldTypeIsRefused() {
        byte[] state = StateCodec.writer().putInt(1).putLong(2L).putLong(3L).putInt(1).putString("x").putInt(9)
                .toByteArray();
        assertThatIllegalStateException().isThrownBy(() -> StateCodec.reader(state).getRow())
                .withMessage("Unknown field type 9 in a saved row");
    }
}
