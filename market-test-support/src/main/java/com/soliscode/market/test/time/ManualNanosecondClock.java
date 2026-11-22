/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.time;

import com.soliscode.market.api.NanosecondClock;

/// Deterministic nanosecond clock for integration tests.
///
/// Allows tests to set and advance nanosecond time without relying on
/// `System.nanoTime()`. Useful for verifying timestamp ordering
/// in audit trails and matching event sequences.
///
/// Thread safety: uses a volatile field. Safe to call from any thread
/// but typically called from the test thread only.
public final class ManualNanosecondClock implements NanosecondClock {

    private volatile long nanos;

    /// Creates a ManualNanosecondClock starting at the given nanosecond value.
    ///
    /// @param startNanos the initial nanosecond value
    public ManualNanosecondClock(final long startNanos) {
        this.nanos = startNanos;
    }

    /// Creates a ManualNanosecondClock starting at 0.
    public ManualNanosecondClock() {
        this(0L);
    }

    /// Sets the current nanosecond value.
    ///
    /// @param value the new nanosecond value
    public void setNanos(final long value) {
        this.nanos = value;
    }

    /// Advances the clock by the given number of nanoseconds.
    ///
    /// @param deltaNanos the number of nanoseconds to advance
    public synchronized void advanceNanos(final long deltaNanos) {
        this.nanos += deltaNanos;
    }

    /// Advances the clock by the given number of milliseconds.
    ///
    /// @param deltaMillis the number of milliseconds to advance
    public synchronized void advanceMillis(final long deltaMillis) {
        this.nanos += deltaMillis * 1_000_000L;
    }

    @Override
    public long nanoTime() {
        return nanos;
    }
}
