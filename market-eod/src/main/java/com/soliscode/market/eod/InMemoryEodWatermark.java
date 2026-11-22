/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.NavigableMap;
import java.util.TreeMap;

/// In-memory EodWatermark, for a venue without persistence and for tests: the cuts are lost when
/// the process stops, as that venue's orders and fills are.
///
/// Thread safety: thread-safe.
public class InMemoryEodWatermark implements EodWatermark {

    private final NavigableMap<LocalDate, Long> positions = new TreeMap<>();
    /// T-0307: the floor, -1 until recorded.
    private long floor = -1L;

    /// Creates an empty in-memory watermark store.
    public InMemoryEodWatermark() {}

    @Override
    public synchronized long lastCommittedPosition(final LocalDate businessDate) {
        return positions.getOrDefault(businessDate, -1L);
    }

    @Override
    public synchronized void writeAtomic(final LocalDate businessDate, final long position) {
        positions.put(businessDate, position);
    }

    @Override
    public synchronized NavigableMap<LocalDate, Long> committed() {
        return new TreeMap<>(positions);
    }

    @Override
    public synchronized long floor() {
        return Math.max(0L, floor);
    }

    @Override
    public synchronized boolean hasFloor() {
        return floor >= 0L;
    }

    @Override
    public synchronized void recordFloor(final long position) {
        this.floor = position;
    }

    /// Forgets every cut (the floor is kept). For the reset between system tests.
    public synchronized void clear() {
        positions.clear();
    }
}
