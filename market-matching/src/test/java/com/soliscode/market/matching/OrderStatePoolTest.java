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

/// Tests for `OrderStatePool`: claim/release lifecycle, exhaustion, field reset.
@Tag("unit")
class OrderStatePoolTest {

    @Test
    @DisplayName("should return not null when pool non empty")
    void shouldReturnNotNullWhenPoolNonEmpty() {
        OrderStatePool pool = new OrderStatePool(10);
        for (int i = 0; i < 5; i++) {
            assertThat(pool.claim()).isNotNull();
        }
    }

    @Test
    @DisplayName("should return null when pool exhausted")
    void shouldReturnNullWhenPoolExhausted() {
        OrderStatePool pool = new OrderStatePool(2);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should reuse slot when released then claimed")
    void shouldReuseSlotWhenReleasedThenClaimed() {
        OrderStatePool pool = new OrderStatePool(1);
        OrderState first = Objects.requireNonNull(pool.claim());
        assertThat(pool.available()).isEqualTo(0);
        pool.release(first);
        assertThat(pool.available()).isEqualTo(1);
        OrderState second = pool.claim();
        assertThat(second).isNotNull();
    }

    @Test
    @DisplayName("should reset fields when claimed")
    void shouldResetFieldsWhenClaimed() {
        OrderStatePool pool = new OrderStatePool(1);
        OrderState state = Objects.requireNonNull(pool.claim());
        state.orderId(42L).price(10000L).leavesQty(100L).cumQty(50L).firmId(7);
        pool.release(state);

        OrderState reclaimed = Objects.requireNonNull(pool.claim());
        assertThat(reclaimed.orderId()).isEqualTo(0L);
        assertThat(reclaimed.price()).isEqualTo(0L);
        assertThat(reclaimed.leavesQty()).isEqualTo(0L);
        assertThat(reclaimed.cumQty()).isEqualTo(0L);
        assertThat(reclaimed.firmId()).isEqualTo(0);
        assertThat(reclaimed.status()).isEqualTo(OrderState.WORKING);
    }

    @Test
    @DisplayName("should support full capacity cycling when claim and release")
    void shouldSupportFullCapacityCyclingWhenClaimAndRelease() {
        int capacity = 50;
        OrderStatePool pool = new OrderStatePool(capacity);
        OrderState[] states = new OrderState[capacity];

        for (int cycle = 0; cycle < 100; cycle++) {
            for (int i = 0; i < capacity; i++) {
                states[i] = Objects.requireNonNull(pool.claim());
                assertThat(states[i]).isNotNull();
            }
            assertThat(pool.available()).isEqualTo(0);

            for (int i = capacity - 1; i >= 0; i--) {
                pool.release(states[i]);
            }
            assertThat(pool.available()).isEqualTo(capacity);
        }
    }

    @Test
    @DisplayName("should report correct capacity")
    void shouldReportCorrectCapacity() {
        OrderStatePool pool = new OrderStatePool(100);
        assertThat(pool.capacity()).isEqualTo(100);
        assertThat(pool.available()).isEqualTo(100);
    }
}
