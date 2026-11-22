/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Record validation + close helper for [Account].
@Tag("unit")
class AccountTest {

    @Test
    void rejectsNonPositiveId() {
        assertThatThrownBy(() -> new Account(
                0, 1, "book", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("account id");
    }

    @Test
    void rejectsNonPositiveFirmId() {
        assertThatThrownBy(() -> new Account(
                1, 0, "book", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firmId");
    }

    @Test
    void rejectsBlankName() {
        assertThatThrownBy(() -> new Account(
                1, 1, "  ", false, 0, 0, 0, 0, 0, 0, 0, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blank");
    }

    @Test
    void withClosedFlipsFlagAndStampsTimestamp() {
        Account original = new Account(
                5, 2, "book-alpha", false,
                100, 200, 300, 400, 500, 600, 700,
                1_000L, 1_000L);
        Account closed = original.withClosed(9_000L);
        assertThat(closed.closed()).isTrue();
        assertThat(closed.updatedAtNanos()).isEqualTo(9_000L);
        assertThat(closed.createdAtNanos()).isEqualTo(1_000L);
        // risk fields preserved
        assertThat(closed.maxOrderNotional()).isEqualTo(100L);
        assertThat(closed.maxDailyNotional()).isEqualTo(700L);
    }

    @Test
    void accountUpdateIsEmptyWhenAllFieldsNull() {
        AccountUpdate empty = new AccountUpdate(null, null, null, null, null, null, null, null);
        assertThat(empty.isEmpty()).isTrue();
        assertThat(empty.touchesRiskFields()).isFalse();
    }

    @Test
    void accountUpdateTouchesRiskFieldsWhenAnyRiskSet() {
        AccountUpdate justNotional = new AccountUpdate(
                null, 100L, null, null, null, null, null, null);
        assertThat(justNotional.isEmpty()).isFalse();
        assertThat(justNotional.touchesRiskFields()).isTrue();
    }

    @Test
    void accountUpdateNameOnlyDoesNotTouchRiskFields() {
        AccountUpdate nameOnly = new AccountUpdate(
                "new-name", null, null, null, null, null, null, null);
        assertThat(nameOnly.isEmpty()).isFalse();
        assertThat(nameOnly.touchesRiskFields()).isFalse();
    }
}
