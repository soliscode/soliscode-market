/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;

/// Generates monotonically increasing TradeReportID (FIX tag 571) values as decimal strings.
///
/// Thread safety: thread-safe (uses `AtomicLong`).
public final class TradeReportIdGenerator {

    private final AtomicLong counter;

    /// Creates a generator starting at the given initial value.
    ///
    /// @param initialValue the starting counter value
    public TradeReportIdGenerator(final long initialValue) {
        this.counter = new AtomicLong(initialValue);
    }

    /// Returns the next trade report ID as a decimal string.
    /// @return the next ID
    public String next() {
        return Long.toString(counter.incrementAndGet());
    }

    /// Returns the current counter value without incrementing.
    /// @return the current value
    public long current() {
        return counter.get();
    }
}
