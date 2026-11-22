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

/// Tests for `StopEntryPool`: claim/release lifecycle, exhaustion, field reset.
@Tag("unit")
class StopEntryPoolTest {

    @Test
    @DisplayName("should claim entry when pool has capacity")
    void shouldClaimEntryWhenPoolHasCapacity() {
        StopEntryPool pool = new StopEntryPool(10);
        StopEntry entry = pool.claim();
        assertThat(entry).isNotNull();
        assertThat(pool.available()).isEqualTo(9);
    }

    @Test
    @DisplayName("should return null when pool exhausted")
    void shouldReturnNullWhenPoolExhausted() {
        StopEntryPool pool = new StopEntryPool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should reset fields when claimed")
    void shouldResetFieldsWhenClaimed() {
        StopEntryPool pool = new StopEntryPool(1);
        StopEntry entry = Objects.requireNonNull(pool.claim());
        entry.orderId(42L).stopPrice(10000L).quantity(200L).side(1).firmId(7);
        pool.release(entry);

        StopEntry reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.orderId()).isEqualTo(0L);
        assertThat(reclaimed.stopPrice()).isEqualTo(0L);
        assertThat(reclaimed.quantity()).isEqualTo(0L);
        assertThat(reclaimed.side()).isEqualTo(0);
        assertThat(reclaimed.firmId()).isEqualTo(0);
        assertThat(reclaimed.state()).isEqualTo(StopEntry.RESTING);
    }

    @Test
    @DisplayName("should release and reclaim")
    void shouldReleaseAndReclaim() {
        StopEntryPool pool = new StopEntryPool(1);
        StopEntry entry = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);
        pool.release(entry);
        assertThat(pool.available()).isEqualTo(1);
        assertThat(pool.claim()).isNotNull();
    }

    @Test
    @DisplayName("should reject non positive capacity")
    void shouldRejectNonPositiveCapacity() {
        assertThatThrownBy(() -> new StopEntryPool(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should support full capacity cycling")
    void shouldSupportFullCapacityCycling() {
        int capacity = 20;
        StopEntryPool pool = new StopEntryPool(capacity);
        StopEntry[] entries = new StopEntry[capacity];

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

    @Test
    @DisplayName("should report correct capacity")
    void shouldReportCorrectCapacity() {
        StopEntryPool pool = new StopEntryPool(64);
        assertThat(pool.capacity()).isEqualTo(64);
        assertThat(pool.available()).isEqualTo(64);
    }
}
