/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/// A custom venue clock (T-0218): venue time starts at a chosen instant and advances at a
/// chosen speed.
///
/// ```
/// venue time = start + (real time − anchor) × rate
/// ```
///
///   - `start`: what the clock reads at the anchor.
///   - `anchor`: the real instant the clock counts from.
///   - `rate`: venue seconds per real second (1 real speed, 2 twice as fast, 0 stopped).
///
/// Two processes given the same three values read the same venue time, to within the difference
/// of their system clocks. That is how every role of a multi-process venue, and a system driving
/// the venue, share one clock: the launcher picks the anchor once and passes it to all of them.
///
/// The clock can be moved while it runs ([#advance], [#setTime], [#setRate]) and put back
/// ([#reset]); a move re-bases `start` and `anchor` at the current real time and tells the
/// listeners. A move is local to this process.
///
/// Thread safety: reads are lock-free and allocation-free from any thread; adjustments are
/// serialized.
public final class ScaledVenueClock implements VenueClock {

    /// The values a reading is computed from; replaced as a whole on every adjustment.
    private record Base(long startMillis, long anchorMillis, double rate) {
        long at(final long realMillis) {
            long elapsed = realMillis - anchorMillis;
            return rate == 1.0d ? startMillis + elapsed : startMillis + (long) (elapsed * rate);
        }
    }

    private final LongSupplier realMillis;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private final Base initial;
    private volatile Base base;

    /// Creates a clock on the system's real time.
    ///
    /// @param start what the clock reads at `anchor`
    /// @param anchor the real instant the clock counts from
    /// @param rate venue seconds per real second, not negative
    public ScaledVenueClock(final Instant start, final Instant anchor, final double rate) {
        this(start, anchor, rate, System::currentTimeMillis);
    }

    /// Creates a clock on a given source of real time (for tests of the clock itself).
    ///
    /// @param start what the clock reads at `anchor`
    /// @param anchor the real instant the clock counts from
    /// @param rate venue seconds per real second, not negative
    /// @param realMillisArg real time in epoch milliseconds
    public ScaledVenueClock(final Instant start, final Instant anchor, final double rate,
            final LongSupplier realMillisArg) {
        this.realMillis = realMillisArg;
        this.initial = new Base(start.toEpochMilli(), anchor.toEpochMilli(), checkedRate(rate));
        this.base = initial;
    }

    /// A clock that reads `offset` away from real time now and runs at `rate` from there.
    ///
    /// @param offset how far from the current real time the clock starts (negative for the past)
    /// @param rate venue seconds per real second, not negative
    /// @return the clock
    public static ScaledVenueClock offsetFromNow(final Duration offset, final double rate) {
        Instant now = Instant.ofEpochMilli(RealTime.millis());
        return new ScaledVenueClock(now.plus(offset), now, rate);
    }

    @Override
    public long millis() {
        return base.at(realMillis.getAsLong());
    }

    @Override
    public double rate() {
        return base.rate;
    }

    @Override
    public void onAdjust(final Runnable listener) {
        listeners.add(listener);
    }

    /// Moves the clock forward (or back, for a negative duration) by `duration` of venue time.
    ///
    /// @param duration how far to move
    public void advance(final Duration duration) {
        adjust(duration.toMillis(), Double.NaN, false);
    }

    /// Sets the clock to `time`; it goes on from there at the current speed.
    ///
    /// @param time the venue time to read now
    public void setTime(final Instant time) {
        adjust(time.toEpochMilli(), Double.NaN, true);
    }

    /// Changes the clock's speed from now on; the current reading is unchanged.
    ///
    /// @param rate venue seconds per real second, not negative
    public void setRate(final double rate) {
        adjust(0L, checkedRate(rate), false);
    }

    /// Puts the clock back on the start, anchor and speed it was created with, undoing every
    /// adjustment: it reads what it would have read had it never been moved.
    public synchronized void reset() {
        base = initial;
        for (final Runnable listener : listeners) {
            listener.run();
        }
    }

    private synchronized void adjust(final long millisArg, final double newRate, final boolean absolute) {
        long real = realMillis.getAsLong();
        Base current = base;
        long now = current.at(real);
        long start = absolute ? millisArg : now + millisArg;
        base = new Base(start, real, Double.isNaN(newRate) ? current.rate : newRate);
        for (final Runnable listener : listeners) {
            listener.run();
        }
    }

    private static double checkedRate(final double rate) {
        if (Double.isNaN(rate) || Double.isInfinite(rate) || rate < 0.0d) {
            throw new IllegalArgumentException("Venue clock rate must be a finite number >= 0, was " + rate);
        }
        return rate;
    }
}
