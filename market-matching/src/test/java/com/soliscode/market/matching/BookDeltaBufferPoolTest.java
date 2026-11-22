/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.UpdateAction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Tests for `BookDeltaBufferPool`: pre-allocation, claim/release round-trip,
/// and pool-exhaustion semantics. Feature 026 pool behavior mirrors
/// `BookChangedBufferPool`.
@Tag("unit")
class BookDeltaBufferPoolTest {

    @Test
    @DisplayName("should return pre allocated buffer when claimed")
    void shouldReturnPreAllocatedBufferWhenClaimed() {
        BookDeltaBufferPool pool = new BookDeltaBufferPool(4, 32, false);
        MutableBookDelta buf = pool.claim();
        assertThat(buf).isNotNull();
        assertThat(buf.maxEntries()).isEqualTo(32);
        assertThat(buf.orderCountEnabled()).isFalse();
    }

    @Test
    @DisplayName("should return buffer to pool when released")
    void shouldReturnBufferToPoolWhenReleased() {
        BookDeltaBufferPool pool = new BookDeltaBufferPool(1, 8, false);
        MutableBookDelta first = pool.claim();
        assertThat(first).isNotNull();
        assertThat(pool.claim()).isNull();

        pool.release(first);
        MutableBookDelta second = pool.claim();
        assertThat(second).isSameAs(first);
    }

    @Test
    @DisplayName("should reset entry count when claimed")
    void shouldResetEntryCountWhenClaimed() {
        BookDeltaBufferPool pool = new BookDeltaBufferPool(1, 8, false);
        MutableBookDelta buf = pool.claim();
        assertThat(buf).isNotNull();
        buf.appendEntry(0, UpdateAction.ADD, 100L, 50L, 0);
        assertThat(buf.entryCount()).isEqualTo(1);
        pool.release(buf);

        MutableBookDelta reclaimed = pool.claim();
        assertThat(reclaimed).isSameAs(buf);
        assertThat(reclaimed.entryCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("should return null when pool exhausted")
    void shouldReturnNullWhenPoolExhausted() {
        BookDeltaBufferPool pool = new BookDeltaBufferPool(2, 8, false);
        pool.claim();
        pool.claim();
        assertThat(pool.claim()).isNull();
    }

    @Test
    @DisplayName("should honor order count flag per pool")
    void shouldHonorOrderCountFlagPerPool() {
        BookDeltaBufferPool withCounts = new BookDeltaBufferPool(1, 8, true);
        BookDeltaBufferPool withoutCounts = new BookDeltaBufferPool(1, 8, false);

        MutableBookDelta withBuf = withCounts.claim();
        MutableBookDelta noBuf = withoutCounts.claim();
        assertThat(withBuf).isNotNull();
        assertThat(noBuf).isNotNull();
        assertThat(withBuf.orderCountEnabled()).isTrue();
        assertThat(noBuf.orderCountEnabled()).isFalse();
    }

    @Test
    @DisplayName("should reject non positive pool size")
    void shouldRejectNonPositivePoolSize() {
        assertThatThrownBy(() -> new BookDeltaBufferPool(0, 8, false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
