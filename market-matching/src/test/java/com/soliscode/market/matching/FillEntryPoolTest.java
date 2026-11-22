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

/// Tests for `FillEntryPool`: claim/release lifecycle, exhaustion, field reset.
@Tag("unit")
class FillEntryPoolTest {

    @Test
    @DisplayName("should claim entry when pool has capacity")
    void shouldClaimEntryWhenPoolHasCapacity() {
        FillEntryPool pool = new FillEntryPool(10);
        FillEntry entry = pool.claim();
        assertThat(entry).isNotNull();
        assertThat(pool.available()).isEqualTo(9);
    }

    @Test
    @DisplayName("should return null when pool exhausted")
    void shouldReturnNullWhenPoolExhausted() {
        FillEntryPool pool = new FillEntryPool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should reset fields when claimed")
    void shouldResetFieldsWhenClaimed() {
        FillEntryPool pool = new FillEntryPool(1);
        FillEntry entry = Objects.requireNonNull(pool.claim());
        entry.fillId(42L);
        entry.buyOrderId(100L);
        entry.sellOrderId(200L);
        entry.fillPrice(10000L);
        entry.fillQty(50L);
        entry.busted(true);
        pool.release(entry);

        FillEntry reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.fillId()).isEqualTo(0L);
        assertThat(reclaimed.buyOrderId()).isEqualTo(0L);
        assertThat(reclaimed.sellOrderId()).isEqualTo(0L);
        assertThat(reclaimed.fillPrice()).isEqualTo(0L);
        assertThat(reclaimed.fillQty()).isEqualTo(0L);
        assertThat(reclaimed.busted()).isFalse();
    }

    @Test
    @DisplayName("should release and reclaim")
    void shouldReleaseAndReclaim() {
        FillEntryPool pool = new FillEntryPool(1);
        FillEntry entry = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);
        pool.release(entry);
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.claim()).isNotNull();
    }

    @Test
    @DisplayName("should reject non positive capacity")
    void shouldRejectNonPositiveCapacity() {
        assertThatThrownBy(() -> new FillEntryPool(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should report correct capacity")
    void shouldReportCorrectCapacity() {
        FillEntryPool pool = new FillEntryPool(64);
        assertThat(pool.capacity()).isEqualTo(64);
        assertThat(pool.available()).isEqualTo(64);
    }

    @Test
    @DisplayName("should support full capacity cycling")
    void shouldSupportFullCapacityCycling() {
        int capacity = 20;
        FillEntryPool pool = new FillEntryPool(capacity);
        FillEntry[] entries = new FillEntry[capacity];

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
