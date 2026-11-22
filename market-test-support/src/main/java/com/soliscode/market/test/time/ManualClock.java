/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.time;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/// Deterministic clock for integration tests. Injected into timer-dependent
/// components (`GtdExpiryMonitor`, `TradingScheduler`,
/// `QuoteWindowManager`) so tests can advance time programmatically
/// without `Thread.sleep`.
///
/// Thread safety: `setNow(Instant)` and `advance(Duration)`
/// use a volatile field. Safe to call from any thread but typically called
/// from the test thread only.
public final class ManualClock extends Clock {

    private volatile Instant now;
    private final ZoneId zone;

    /// Creates a ManualClock starting at the given instant in UTC.
    ///
    /// @param startTime the initial time
    public ManualClock(final Instant startTime) {
        this.now = startTime;
        this.zone = ZoneOffset.UTC;
    }

    /// Creates a ManualClock starting at `Instant.EPOCH`.
    public ManualClock() {
        this(Instant.EPOCH);
    }

    /// Sets the current clock value.
    ///
    /// @param instant the new clock instant
    public void setNow(final Instant instant) {
        this.now = instant;
    }

    /// Advances the clock by the given duration.
    ///
    /// @param duration the amount of time to advance
    public void advance(final Duration duration) {
        this.now = this.now.plus(duration);
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(final ZoneId zoneArg) {
        // ManualClock always uses UTC
        return this;
    }

    @Override
    public Instant instant() {
        return now;
    }

    @Override
    public long millis() {
        return now.toEpochMilli();
    }
}
