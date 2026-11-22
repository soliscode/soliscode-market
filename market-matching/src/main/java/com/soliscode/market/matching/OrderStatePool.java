/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

/// Fixed-size array-backed pool of `OrderState` instances.
///
/// Pre-allocated at construction; no heap allocation after construction.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
public final class OrderStatePool {

    private final OrderState[] pool;
    // index of next free slot
    private int freeHead;

    /// Creates a pool of order state instances.
    ///
    /// @param capacity maximum number of entries
    public OrderStatePool(final int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacity);
        }
        pool = new OrderState[capacity];
        for (int i = 0; i < capacity; i++) {
            pool[i] = new OrderState();
        }
        freeHead = 0;
    }

    /// Claims an `OrderState` from the pool, resetting all fields.
    ///
    /// @return a clean state, or `null` if the pool is exhausted
    public @Nullable OrderState claim() {
        if (freeHead >= pool.length) {
            return null;
        }
        OrderState state = pool[freeHead++];
        state.reset();
        return state;
    }

    /// Returns an `OrderState` to the pool.
    ///
    /// @param state the state to release; must not be null
    public void release(final OrderState state) {
        pool[--freeHead] = state;
    }

    /// Returns the current number of free (available) entries.
    ///
    /// @return available entry count
    public int available() {
        return pool.length - freeHead;
    }

    /// Returns the total pool capacity.
    ///
    /// @return pool capacity
    public int capacity() {
        return pool.length;
    }

    /// Resets the pool to its initial state with all entries available.
    /// All previously claimed entries become reclaimable. Each entry is reset
    /// on next `.claim()` call as usual.
    public void resetAll() {
        freeHead = 0;
    }
}
