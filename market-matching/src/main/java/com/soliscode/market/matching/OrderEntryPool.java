/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

/// Fixed-size array-backed pool of `OrderEntry` instances.
///
/// Pre-allocated at construction; no heap allocation after construction.
/// Uses a stack-based (LIFO) free list for O(1) claim and release.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
public final class OrderEntryPool {

    private final OrderEntry[] pool;
    // index of next free slot
    private int freeHead;

    /// Creates a pool of order entries.
    ///
    /// @param capacity maximum number of entries; must be positive
    public OrderEntryPool(final int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacity);
        }
        pool = new OrderEntry[capacity];
        for (int i = 0; i < capacity; i++) {
            pool[i] = new OrderEntry();
        }
        freeHead = 0;
    }

    /// Claims an `OrderEntry` from the pool, resetting all fields.
    ///
    /// @return a clean entry, or `null` if the pool is exhausted
    public @Nullable OrderEntry claim() {
        if (freeHead >= pool.length) {
            return null;
        }
        OrderEntry entry = pool[freeHead++];
        entry.reset();
        return entry;
    }

    /// Returns an `OrderEntry` to the pool.
    ///
    /// @param entry the entry to release; must not be null
    public void release(final OrderEntry entry) {
        pool[--freeHead] = entry;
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
}
