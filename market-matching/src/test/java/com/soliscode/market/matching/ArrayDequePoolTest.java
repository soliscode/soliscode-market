/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayDeque;
import java.util.Objects;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `ArrayDequePool`: claim/release cycle, exhaustion, clear-on-release.
@Tag("unit")
class ArrayDequePoolTest {

    @Test
    @DisplayName("should claim non null when pool has capacity")
    void shouldClaimNonNullWhenPoolHasCapacity() {
        ArrayDequePool<String> pool = new ArrayDequePool<>(4, 8);
        ArrayDeque<String> deque = pool.claim();
        assertThat(deque).isNotNull();
    }

    @Test
    @DisplayName("should return null when pool exhausted")
    void shouldReturnNullWhenPoolExhausted() {
        ArrayDequePool<String> pool = new ArrayDequePool<>(2, 8);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should release and reclaim when deque returned")
    void shouldReleaseAndReclaimWhenDequeReturned() {
        ArrayDequePool<String> pool = new ArrayDequePool<>(1, 8);
        ArrayDeque<String> first = pool.claim();
        assertThat(pool.claim()).isNull();

        pool.release(Objects.requireNonNull(first));
        ArrayDeque<String> second = pool.claim();
        assertThat(second).isNotNull();
        assertThat(second).isSameAs(first);
    }

    @Test
    @DisplayName("should return correct capacity")
    void shouldReturnCorrectCapacity() {
        ArrayDequePool<String> pool = new ArrayDequePool<>(16, 4);
        assertThat(pool.capacity()).isEqualTo(16);
    }

    @Test
    @DisplayName("should reject non positive capacity")
    void shouldRejectNonPositiveCapacity() {
        assertThatThrownBy(() -> new ArrayDequePool<String>(0, 8))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ArrayDequePool<String>(-1, 8))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("should claim all and exhaust")
    void shouldClaimAllAndExhaust() {
        int cap = 5;
        ArrayDequePool<Integer> pool = new ArrayDequePool<>(cap, 4);
        for (int i = 0; i < cap; i++) {
            assertThat(pool.claim()).isNotNull();
        }
        assertThat(pool.claim()).isNull();
    }
}
