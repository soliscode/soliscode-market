/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `FillEntry`: field access and reset.
@Tag("unit")
class FillEntryTest {

    @Test
    @DisplayName("should expose all fields when set")
    void shouldExposeAllFieldsWhenSet() {
        FillEntry e = new FillEntry();
        e.fillId(100L);
        e.buyOrderId(200L);
        e.sellOrderId(300L);
        e.fillPrice(10000L);
        e.fillQty(50L);
        e.busted(true);

        assertThat(e.fillId()).isEqualTo(100L);
        assertThat(e.buyOrderId()).isEqualTo(200L);
        assertThat(e.sellOrderId()).isEqualTo(300L);
        assertThat(e.fillPrice()).isEqualTo(10000L);
        assertThat(e.fillQty()).isEqualTo(50L);
        assertThat(e.busted()).isTrue();
    }

    @Test
    @DisplayName("should reset all fields when reset called")
    void shouldResetAllFieldsWhenResetCalled() {
        FillEntry e = new FillEntry();
        e.fillId(100L);
        e.buyOrderId(200L);
        e.sellOrderId(300L);
        e.fillPrice(10000L);
        e.fillQty(50L);
        e.busted(true);

        e.reset();

        assertThat(e.fillId()).isEqualTo(0L);
        assertThat(e.buyOrderId()).isEqualTo(0L);
        assertThat(e.sellOrderId()).isEqualTo(0L);
        assertThat(e.fillPrice()).isEqualTo(0L);
        assertThat(e.fillQty()).isEqualTo(0L);
        assertThat(e.busted()).isFalse();
    }
}
