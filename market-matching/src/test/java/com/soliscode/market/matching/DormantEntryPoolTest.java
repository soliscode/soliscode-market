/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `DormantEntryPool`: claim/release lifecycle, exhaustion, field reset.
@Tag("unit")
class DormantEntryPoolTest {

    @Test
    @DisplayName("should claim entry when pool has capacity")
    void shouldClaimEntryWhenPoolHasCapacity() {
        DormantEntryPool pool = new DormantEntryPool(10);
        DormantEntry entry = pool.claim();
        assertThat(entry).isNotNull();
        assertThat(pool.available()).isEqualTo(9);
    }

    @Test
    @DisplayName("should return null when pool exhausted")
    void shouldReturnNullWhenPoolExhausted() {
        DormantEntryPool pool = new DormantEntryPool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should reset fields when claimed")
    void shouldResetFieldsWhenClaimed() {
        DormantEntryPool pool = new DormantEntryPool(1);
        DormantEntry entry = Objects.requireNonNull(pool.claim());
        entry.orderId = 42L;
        entry.pegType = 3;
        entry.side = 1;
        entry.dormancyReason = DormantEntry.CROSSING_PREVENTION;
        entry.subArraySlot = 5;
        pool.release(entry);

        DormantEntry reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.orderId).isEqualTo(0L);
        assertThat(reclaimed.pegType).isEqualTo((byte) 0);
        assertThat(reclaimed.side).isEqualTo((byte) 0);
        assertThat(reclaimed.dormancyReason).isEqualTo((byte) 0);
        assertThat(reclaimed.subArraySlot).isEqualTo(-1);
    }

    @Test
    @DisplayName("should release and reclaim")
    void shouldReleaseAndReclaim() {
        DormantEntryPool pool = new DormantEntryPool(1);
        DormantEntry entry = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);
        pool.release(entry);
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.claim()).isNotNull();
    }

    @Test
    @DisplayName("should reject non positive capacity")
    void shouldRejectNonPositiveCapacity() {
        assertThatThrownBy(() -> new DormantEntryPool(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should report correct capacity")
    void shouldReportCorrectCapacity() {
        DormantEntryPool pool = new DormantEntryPool(64);
        assertThat(pool.capacity()).isEqualTo(64);
        assertThat(pool.available()).isEqualTo(64);
    }

    @Test
    @DisplayName("should support full capacity cycling")
    void shouldSupportFullCapacityCycling() {
        int capacity = 20;
        DormantEntryPool pool = new DormantEntryPool(capacity);
        DormantEntry[] entries = new DormantEntry[capacity];

        for (int cycle = 0; cycle < 50; cycle++) {
            for (int i = 0; i < capacity; i++) {
                entries[i] = Objects.requireNonNull(pool.claim());
                assertThat(entries[i]).isNotNull();
            }
            assertThat(pool.available()).isEqualTo(0);
            for (int i = capacity - 1; i >= 0; i--) {
                pool.release(entries[i]);
            }
            assertThat(pool.available()).isEqualTo(capacity);
        }
    }
}
