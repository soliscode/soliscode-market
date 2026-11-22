/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.marketdata;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [MarketDataSlotBinding]'s validation.
@Tag("unit")
class MarketDataSlotBindingTest {

    @Test
    @DisplayName("a binding requires a slot and a process that are not negative, and who bound it")
    void requiredFields() {
        rejects(() -> new MarketDataSlotBinding(-1, 0, 1L, 0L, "op"), "slot must not be negative: -1");
        rejects(() -> new MarketDataSlotBinding(0, -2, 1L, 0L, "op"), "process must not be negative: -2");
        rejects(() -> new MarketDataSlotBinding(0, 0, 1L, 0L, null), "boundBy required");
        rejects(() -> new MarketDataSlotBinding(0, 0, 1L, 0L, " "), "boundBy required");
        assertThat(new MarketDataSlotBinding(0, 0, 1L, 0L, "op").boundBy()).isEqualTo("op");
    }

    private static void rejects(final ThrowingCallable construct, final String message) {
        assertThatThrownBy(construct).isInstanceOf(IllegalArgumentException.class).hasMessage(message);
    }
}
