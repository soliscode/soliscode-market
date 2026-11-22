/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Record validation + suspend/resume copy helpers for [Firm].
@Tag("unit")
class FirmTest {

    @Test
    void rejectsNonPositiveId() {
        assertThatThrownBy(() -> new Firm(0, "alpha", false, false, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("firm id");
    }

    @Test
    @SuppressWarnings("NullAway")
    void rejectsNullName() {
        assertThatThrownBy(() -> new Firm(1, null, false, false, 0L, 0L))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void rejectsBlankName() {
        assertThatThrownBy(() -> new Firm(1, "   ", false, false, 0L, 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("blank");
    }

    @Test
    void withSuspendedFlipsFlagAndStampsTimestamp() {
        Firm original = new Firm(3, "bravo", true, false, 100L, 100L);
        Firm suspended = original.withSuspended(500L);
        assertThat(suspended.suspended()).isTrue();
        assertThat(suspended.updatedAtNanos()).isEqualTo(500L);
        assertThat(suspended.createdAtNanos()).isEqualTo(100L);
        // other fields preserved
        assertThat(suspended.id()).isEqualTo(3);
        assertThat(suspended.name()).isEqualTo("bravo");
        assertThat(suspended.smpEnabled()).isTrue();
    }

    @Test
    void withResumedFlipsFlag() {
        Firm suspended = new Firm(7, "charlie", false, true, 0L, 200L);
        Firm resumed = suspended.withResumed(900L);
        assertThat(resumed.suspended()).isFalse();
        assertThat(resumed.updatedAtNanos()).isEqualTo(900L);
    }
}
