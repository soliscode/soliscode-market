/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `DormantEntry`: field access and reset.
@Tag("unit")
class DormantEntryTest {

    @Test
    @DisplayName("should expose all fields when set")
    void shouldExposeAllFieldsWhenSet() {
        DormantEntry e = new DormantEntry();
        e.orderId(42L);
        e.pegType((byte) 3);
        e.side((byte) 1);
        e.dormancyReason(DormantEntry.CROSSING_PREVENTION);
        e.subArraySlot(7);

        assertThat(e.orderId()).isEqualTo(42L);
        assertThat(e.pegType()).isEqualTo((byte) 3);
        assertThat(e.side()).isEqualTo((byte) 1);
        assertThat(e.dormancyReason()).isEqualTo(DormantEntry.CROSSING_PREVENTION);
        assertThat(e.subArraySlot()).isEqualTo(7);
    }

    @Test
    @DisplayName("should reset all fields when reset called")
    void shouldResetAllFieldsWhenResetCalled() {
        DormantEntry e = new DormantEntry();
        e.orderId(99L);
        e.pegType((byte) 2);
        e.side((byte) 1);
        e.dormancyReason(DormantEntry.NON_CONTINUOUS_PHASE);
        e.subArraySlot(5);

        e.reset();

        assertThat(e.orderId()).isEqualTo(0L);
        assertThat(e.pegType()).isEqualTo((byte) 0);
        assertThat(e.side()).isEqualTo((byte) 0);
        assertThat(e.dormancyReason()).isEqualTo((byte) 0);
        assertThat(e.subArraySlot()).isEqualTo(-1);
    }

    @Test
    @DisplayName("should expose dormancy reason constants")
    void shouldExposeDormancyReasonConstants() {
        assertThat(DormantEntry.REFERENCE_UNAVAILABLE).isEqualTo((byte) 0);
        assertThat(DormantEntry.CROSSING_PREVENTION).isEqualTo((byte) 1);
        assertThat(DormantEntry.NON_CONTINUOUS_PHASE).isEqualTo((byte) 2);
    }
}
