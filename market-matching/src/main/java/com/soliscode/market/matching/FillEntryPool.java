/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.jspecify.annotations.Nullable;

/// Fixed-size array-backed pool of `FillEntry` instances.
/// Allocation-free after construction. Single-threaded (matching thread only).
///
/// Its size is `market.matching.order-state-pool-size` per shard. T-0271: it is the bust
/// window: the most recent fills that size can hold are bustable; when the pool is empty the
/// oldest fill leaves the index for the newest ([AdminCommandProcessor#recordFill]).
///
/// Thread safety: NOT thread-safe. Single-threaded access on matching thread.
public final class FillEntryPool {

    private final FillEntry[] entries;
    private int top;

    /// Creates a pool of fill entries.
    ///
    /// @param capacity maximum number of fill entries; must be positive
    public FillEntryPool(final int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacity);
        }
        entries = new FillEntry[capacity];
        for (int i = 0; i < capacity; i++) {
            entries[i] = new FillEntry();
        }
        top = capacity;
    }

    /// Claims a `FillEntry` from the pool.
    ///
    /// @return a reset entry, or `null` if exhausted
    public @Nullable FillEntry claim() {
        if (top == 0) {
            return null;
        }
        FillEntry e = entries[--top];
        e.reset();
        return e;
    }

    /// Returns a `FillEntry` to the pool.
    ///
    /// @param e the entry to release
    public void release(final FillEntry e) {
        entries[top++] = e;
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
        return entries.length;
    }
}
