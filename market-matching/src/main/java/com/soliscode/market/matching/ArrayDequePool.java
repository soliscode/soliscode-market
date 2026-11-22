/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayDeque;

import org.jspecify.annotations.Nullable;

/// Fixed-size pool of pre-allocated `ArrayDeque` instances.
///
/// Used by `OrderBook` and `StopList` to avoid allocating new deques
/// when a new price level is created. No heap allocation after construction.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
///
/// @param <E> the element type of the deques
public final class ArrayDequePool<E> {

    @SuppressWarnings("unchecked")
    private final ArrayDeque<E>[] pool;
    private int freeHead;

    /// Creates a pool of pre-allocated `ArrayDeque` instances.
    ///
    /// @param capacity number of deques to pre-allocate; must be positive
    /// @param initialDequeSize initial capacity hint for each `ArrayDeque`
    @SuppressWarnings("unchecked")
    public ArrayDequePool(final int capacity, final int initialDequeSize) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacity);
        }
        pool = new ArrayDeque[capacity];
        for (int i = 0; i < capacity; i++) {
            pool[i] = new ArrayDeque<>(initialDequeSize);
        }
        freeHead = 0;
    }

    /// Claims an empty `ArrayDeque` from the pool.
    ///
    /// @return an empty deque, or `null` if the pool is exhausted
    public @Nullable ArrayDeque<E> claim() {
        if (freeHead >= pool.length) {
            return null;
        }
        return pool[freeHead++];
    }

    /// Returns an empty `ArrayDeque` to the pool. The caller must clear the deque before returning.
    ///
    /// @param deque the deque to release; must be empty
    public void release(final ArrayDeque<E> deque) {
        pool[--freeHead] = deque;
    }

    /// Returns whether a deque can be claimed without exhausting the pool.
    ///
    /// @return `true` if at least one deque is free
    public boolean hasFree() {
        return freeHead < pool.length;
    }

    /// Returns the total pool capacity.
    ///
    /// @return the total number of deques in this pool
    public int capacity() {
        return pool.length;
    }
}
