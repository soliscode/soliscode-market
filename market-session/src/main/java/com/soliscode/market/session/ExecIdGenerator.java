/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

/// Generates monotonically increasing ExecID (FIX tag 17) values as decimal strings.
///
/// Counter is persisted across restarts to ensure uniqueness. In Topology A the
/// counter starts at 1; in Topology B/C it is restored from the persisted value.
///
/// Thread safety: thread-safe (uses `AtomicLong`).
public final class ExecIdGenerator {

    private final AtomicLong counter;

    /// Constructs a generator starting at `initialValue + 1`.
    ///
    /// @param initialValue the last issued value; next call to `next()` returns `initialValue + 1`
    public ExecIdGenerator(final long initialValue) {
        this.counter = new AtomicLong(initialValue);
    }

    /// Returns the next ExecID as a decimal string.
    ///
    /// @return the next monotonically increasing ExecID
    public String next() {
        return Long.toString(counter.incrementAndGet());
    }

    /// T-0269: raises the counter to at least `floor`, so the next id is above it (a spare that
    /// takes over issues ids above every one its predecessor did).
    ///
    /// @param floor the lowest value the counter may have
    public void raiseFloor(final long floor) {
        counter.accumulateAndGet(floor, Math::max);
    }

    /// Returns the current (last issued) counter value. Used for persistence on shutdown.
    ///
    /// @return the last issued counter value
    public long current() {
        return counter.get();
    }
}
