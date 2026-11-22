/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

/// Fixed-size array-backed pool of `StopEntry` instances.
///
/// Pre-allocated at construction; no heap allocation after construction.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
public final class StopEntryPool {

    private final StopEntry[] pool;
    private int freeHead;

    /// Creates a pool of stop entries.
    ///
    /// @param capacity maximum number of entries; must be positive
    public StopEntryPool(final int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacity);
        }
        pool = new StopEntry[capacity];
        for (int i = 0; i < capacity; i++) {
            pool[i] = new StopEntry();
        }
        freeHead = 0;
    }

    /// Claims a `StopEntry` from the pool, resetting all fields.
    ///
    /// @return a clean entry, or `null` if the pool is exhausted
    public @Nullable StopEntry claim() {
        if (freeHead >= pool.length) {
            return null;
        }
        StopEntry entry = pool[freeHead++];
        entry.reset();
        return entry;
    }

    /// Returns a `StopEntry` to the pool.
    ///
    /// @param entry the entry to release; must not be null
    public void release(final StopEntry entry) {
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
