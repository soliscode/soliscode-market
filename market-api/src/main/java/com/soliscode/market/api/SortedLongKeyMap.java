/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

/// Allocation-free sorted map from `long` keys to values.
///
/// Backed by pre-allocated parallel arrays (`long[]` keys, `V[]` values).
/// Uses binary-search lookup and `System.arraycopy` shift for insert/remove.
/// No heap allocation after construction.
///
/// Characteristics:
///
///   - O(log N) lookup
///   - O(N) insert/remove (acceptable for N < ~500 active price levels)
///   - O(1) first-key access (`.firstKey()`/`.lastKey()`)
///   - Cache-line-friendly sequential iteration for depth traversal
///   - Index-based iteration — no Iterator object allocation during traversal
///
///
///
/// Thread safety: NOT thread-safe. Single-threaded access is assumed (owned by
/// one InstrumentProcessor thread). Callers must not share a cursor across threads.
///
/// Bid side convention: keys are stored as `Long.MAX_VALUE - price` so that
/// the best bid (highest price) appears at index 0 (ascending key order).
///
/// @param <V> value type
@SuppressWarnings("unchecked")
public final class SortedLongKeyMap<V> {

    private final long[] keys;
    private final @Nullable Object[] values;
    private final int capacity;
    private int size;

    /// Constructs a new map with the given maximum capacity.
    ///
    /// @param capacityArg maximum number of entries; must be positive
    public SortedLongKeyMap(final int capacityArg) {
        if (capacityArg <= 0) {
            throw new IllegalArgumentException("Capacity must be positive: " + capacityArg);
        }
        this.capacity = capacityArg;
        this.keys = new long[capacityArg];
        this.values = new Object[capacityArg];
        this.size = 0;
    }

    /// Returns the number of entries currently in the map.
    ///
    /// @return the entry count
    public int size() {
        return size;
    }

    /// Returns true if the map contains no entries.
    ///
    /// @return `true` if empty
    public boolean isEmpty() {
        return size == 0;
    }

    /// Returns true if the map has reached its maximum capacity.
    ///
    /// @return `true` if full
    public boolean isFull() {
        return size == capacity;
    }

    /// Returns the value associated with the given key, or `null` if not found.
    ///
    /// @param key the search key
    ///
    /// @return the associated value, or `null`
    public @Nullable V get(final long key) {
        int idx = binarySearch(key);
        return idx >= 0 ? (V) values[idx] : null;
    }

    /// Returns true if the map contains an entry for the given key.
    ///
    /// @param key the search key
    ///
    /// @return `true` if found
    public boolean containsKey(final long key) {
        return binarySearch(key) >= 0;
    }

    /// Inserts or replaces the value for the given key.
    ///
    /// If the key already exists, the existing value is replaced and the old value
    /// is returned. If the key is new and the map is at capacity, throws
    /// `IllegalStateException`.
    ///
    /// @param key the key
    /// @param value the value; must not be null
    ///
    /// @return the previous value, or `null` if the key was new
    /// @throws IllegalStateException if the map is at capacity and the key is new
    public @Nullable V put(final long key, final V value) {
        int idx = binarySearch(key);
        if (idx >= 0) {
            // Key exists — replace
            V old = (V) values[idx];
            values[idx] = value;
            return old;
        }
        // Key not found — insert at insertion point
        if (size == capacity) {
            throw new IllegalStateException("SortedLongKeyMap is at capacity: " + capacity);
        }
        int insertAt = -(idx + 1);
        if (insertAt < size) {
            System.arraycopy(keys, insertAt, keys, insertAt + 1, size - insertAt);
            System.arraycopy(values, insertAt, values, insertAt + 1, size - insertAt);
        }
        keys[insertAt] = key;
        values[insertAt] = value;
        size++;
        return null;
    }

    /// Removes the entry for the given key.
    ///
    /// @param key the key to remove
    ///
    /// @return the removed value, or `null` if the key was not found
    public @Nullable V remove(final long key) {
        int idx = binarySearch(key);
        if (idx < 0) {
            return null;
        }
        V old = (V) values[idx];
        int remaining = size - idx - 1;
        if (remaining > 0) {
            System.arraycopy(keys, idx + 1, keys, idx, remaining);
            System.arraycopy(values, idx + 1, values, idx, remaining);
        }
        // clear tail to allow GC of value
        values[size - 1] = null;
        size--;
        return old;
    }

    /// Returns the smallest key in the map (index 0).
    ///
    /// @return the smallest key
    /// @throws IllegalStateException if the map is empty
    public long firstKey() {
        if (size == 0) {
            throw new IllegalStateException("Map is empty");
        }
        return keys[0];
    }

    /// Returns the largest key in the map (index size-1).
    ///
    /// @return the largest key
    /// @throws IllegalStateException if the map is empty
    public long lastKey() {
        if (size == 0) {
            throw new IllegalStateException("Map is empty");
        }
        return keys[size - 1];
    }

    /// Returns the value at index 0 (the entry with the smallest key).
    ///
    /// @return the first value
    /// @throws IllegalStateException if the map is empty
    public V firstValue() {
        if (size == 0) {
            throw new IllegalStateException("Map is empty");
        }
        return (V) Objects.requireNonNull(values[0]);
    }

    /// Returns the key at the given index (0 = smallest key).
    ///
    /// @param index 0-based index; must be in [0, size)
    ///
    /// @return the key at the given index
    public long keyAt(final int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for size " + size);
        }
        return keys[index];
    }

    /// Returns the value at the given index (0 = smallest key).
    ///
    /// @param index 0-based index; must be in [0, size)
    ///
    /// @return the value at the given index
    public V valueAt(final int index) {
        if (index < 0 || index >= size) {
            throw new IndexOutOfBoundsException("Index " + index + " out of bounds for size " + size);
        }
        return (V) Objects.requireNonNull(values[index]);
    }

    /// Iterates all entries in ascending key order using a primitive index loop.
    /// No Iterator object is allocated.
    ///
    /// The consumer receives (key, value) for each entry. The map must not be
    /// modified during iteration.
    ///
    /// @param consumer the callback for each entry
    public void forEach(final BiConsumer<Long, V> consumer) {
        for (int i = 0; i < size; i++) {
            consumer.accept(keys[i], (V) values[i]);
        }
    }

    /// Iterates all values in ascending key order.
    /// No Iterator object is allocated.
    ///
    /// @param consumer the callback for each value
    public void forEachValue(final Consumer<V> consumer) {
        for (int i = 0; i < size; i++) {
            consumer.accept((V) values[i]);
        }
    }

    /// Removes all entries from the map. Nulls out value references for GC.
    public void clear() {
        for (int i = 0; i < size; i++) {
            values[i] = null;
        }
        size = 0;
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /// Binary search for the given key in the sorted keys array.
    ///
    /// @param key the search key
    ///
    /// @return the index if found; `-(insertionPoint + 1)` if not found
    private int binarySearch(final long key) {
        int lo = 0;
        int hi = size - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            long midKey = keys[mid];
            if (midKey < key) {
                lo = mid + 1;
            } else if (midKey > key) {
                hi = mid - 1;
            } else {
                return mid;
            }
        }
        return -(lo + 1);
    }
}
