/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.aggregation;

import java.util.concurrent.atomic.AtomicReferenceArray;

import com.soliscode.market.api.PublishedTotals;

/// T-0584 (ADR 058, section 4) — a table from a `long` key to an immutable
/// [PublishedTotals.Pair], written by one thread and read by others without a lock and with no
/// allocation.
///
/// Open addressing with linear probing. A key, once in, is never removed: its value goes to
/// [PublishedTotals.Pair#ZERO]. The writer puts a slot's key before its value, and the value with
/// release semantics; a reader takes the value with acquire semantics, then the key, so a reader
/// that sees a value sees its key. When the table is half full the writer builds a larger one and
/// publishes it through a volatile field.
///
/// Thread safety: [#put] and [#clear] from one thread; [#get] from any.
final class PairTable {

    private static final int INITIAL = 1024;

    private volatile Slots slots = new Slots(INITIAL);
    /// How many values were written, for a test that a publication writes each key once.
    private long writes;

    /// One generation of the table.
    private static final class Slots {
        private final long[] keys;
        private final AtomicReferenceArray<PublishedTotals.Pair> values;
        private final int mask;
        private int size;

        Slots(final int capacity) {
            this.keys = new long[capacity];
            this.values = new AtomicReferenceArray<>(capacity);
            this.mask = capacity - 1;
        }
    }

    /// The value of a key.
    ///
    /// @param key the key
    /// @return its value, [PublishedTotals.Pair#ZERO] if it has none
    PublishedTotals.Pair get(final long key) {
        Slots s = slots;
        int at = index(key, s.mask);
        while (true) {
            PublishedTotals.Pair value = s.values.get(at);
            if (value == null) {
                return PublishedTotals.Pair.ZERO;
            }
            if (s.keys[at] == key) {
                return value;
            }
            at = (at + 1) & s.mask;
        }
    }

    /// Sets the value of a key.
    ///
    /// @param key the key
    /// @param value its value
    void put(final long key, final PublishedTotals.Pair value) {
        writes++;
        Slots s = slots;
        if ((s.size + 1) * 2 > s.keys.length) {
            s = grow(s);
        }
        putIn(s, key, value);
    }

    /// How many values were written since the table was made.
    ///
    /// @return the count; the writer's thread only
    long writes() {
        return writes;
    }

    /// Sets every value to [PublishedTotals.Pair#ZERO]: a copy that is dropped reads as nothing.
    void clear() {
        slots = new Slots(INITIAL);
    }

    private static void putIn(final Slots s, final long key, final PublishedTotals.Pair value) {
        int at = index(key, s.mask);
        while (true) {
            PublishedTotals.Pair held = s.values.get(at);
            if (held == null) {
                s.keys[at] = key;
                s.values.set(at, value);
                s.size++;
                return;
            }
            if (s.keys[at] == key) {
                s.values.set(at, value);
                return;
            }
            at = (at + 1) & s.mask;
        }
    }

    private Slots grow(final Slots old) {
        Slots next = new Slots(old.keys.length * 2);
        for (int i = 0; i < old.keys.length; i++) {
            PublishedTotals.Pair value = old.values.get(i);
            if (value != null) {
                putIn(next, old.keys[i], value);
            }
        }
        slots = next;
        return next;
    }

    private static int index(final long key, final int mask) {
        long h = key * 0x9E37_79B9_7F4A_7C15L;
        return (int) (h ^ (h >>> 32)) & mask;
    }
}
