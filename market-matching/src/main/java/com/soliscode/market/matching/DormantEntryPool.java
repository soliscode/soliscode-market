/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

/// Pre-allocated fixed-size pool of `DormantEntry` instances. Follows the same
/// pattern as `OrderStatePool` and `StopEntryPool`.
///
/// Thread safety: NOT thread-safe. Single-threaded access on matching thread.
public final class DormantEntryPool {

    private final DormantEntry[] pool;
    private int top;

    /// Creates a pool of dormant entries.
    ///
    /// @param capacity max number of dormant entries
    public DormantEntryPool(final int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacity);
        }
        pool = new DormantEntry[capacity];
        for (int i = 0; i < capacity; i++) {
            pool[i] = new DormantEntry();
        }
        top = capacity;
    }

    /// Returns a reset `DormantEntry`, or `null` on exhaustion.
    ///
    /// @return a reset entry, or `null` if the pool is empty
    public @Nullable DormantEntry claim() {
        if (top == 0) {
            return null;
        }
        DormantEntry e = pool[--top];
        e.reset();
        return e;
    }

    /// Returns a `DormantEntry` to the pool.
    ///
    /// @param e the entry to release
    public void release(final DormantEntry e) {
        pool[top++] = e;
    }

    /// Returns the current number of free (available) entries.
    ///
    /// @return available entry count
    public int available() {
        return top;
    }

    /// Returns the total pool capacity.
    ///
    /// @return pool capacity
    public int capacity() {
        return pool.length;
    }
}
