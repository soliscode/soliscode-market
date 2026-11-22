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

@Tag("unit")
class OrderEntryPoolTest {

    @Test
    @DisplayName("should report full capacity after construction")
    void shouldReportFullCapacityAfterConstruction() {
        OrderEntryPool pool = new OrderEntryPool(10);
        assertThat(pool.available()).isEqualTo(10);
        assertThat(pool.capacity()).isEqualTo(10);
    }

    @Test
    @DisplayName("should claim entry and decrement available")
    void shouldClaimEntryAndDecrementAvailable() {
        OrderEntryPool pool = new OrderEntryPool(5);
        OrderEntry entry = pool.claim();
        assertThat(entry).isNotNull();
        assertThat(pool.available()).isEqualTo(4);
    }

    @Test
    @DisplayName("should reset entry fields on claim")
    void shouldResetEntryFieldsOnClaim() {
        OrderEntryPool pool = new OrderEntryPool(5);
        OrderEntry entry = Objects.requireNonNull(pool.claim());
        entry.orderId(42L).price(10000L).quantity(100L);
        pool.release(entry);

        OrderEntry reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.orderId()).isEqualTo(0L);
        assertThat(reclaimed.price()).isEqualTo(0L);
        assertThat(reclaimed.quantity()).isEqualTo(0L);
    }

    @Test
    @DisplayName("should return null when exhausted")
    void shouldReturnNullWhenExhausted() {
        OrderEntryPool pool = new OrderEntryPool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should release and reclaim entry")
    void shouldReleaseAndReclaimEntry() {
        OrderEntryPool pool = new OrderEntryPool(1);
        OrderEntry entry = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);

        pool.release(entry);
        assertThat(pool.available()).isEqualTo(1);

        OrderEntry reclaimed = pool.claim();
        assertThat(reclaimed).isNotNull();
    }

    @Test
    @DisplayName("should reject non positive capacity")
    void shouldRejectNonPositiveCapacity() {
        assertThatThrownBy(() -> new OrderEntryPool(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrderEntryPool(-1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should return correct capacity")
    void shouldReturnCorrectCapacity() {
        OrderEntryPool pool = new OrderEntryPool(100);
        assertThat(pool.capacity()).isEqualTo(100);
    }

    @Test
    @DisplayName("should claim all and exhaust")
    void shouldClaimAllAndExhaust() {
        int cap = 8;
        OrderEntryPool pool = new OrderEntryPool(cap);
        for (int i = 0; i < cap; i++) {
            assertThat(pool.claim()).isNotNull();
        }
        assertThat(pool.available()).isEqualTo(0);
        assertThat(pool.claim()).isNull();
    }
}
