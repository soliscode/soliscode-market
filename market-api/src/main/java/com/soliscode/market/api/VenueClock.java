/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

/// The venue's wall clock (T-0218): the one source of time of day for every decision the venue
/// makes by the clock — the trading schedule, auction deadlines, good-till-date expiry, quote
/// windows, end of day, and the timestamps it puts on what it sends.
///
/// In production it is the system clock ([#SYSTEM]). A venue can instead be started on a custom
/// clock ([ScaledVenueClock]) that begins at another time and runs at another speed, so that
/// tests are independent of the time of day and a system driving the venue (a simulator) can
/// make the venue's time run like its own.
///
/// Venue time and real time are different things. Real time (`System.nanoTime()`) still
/// measures latency, I/O timeouts, heartbeats and leases. Anything that waits for a point in
/// venue time must convert the wait with [#realNanosUntil] or [#toRealNanos], because a venue
/// second is not a real second when [#rate] is not 1.
///
/// Thread safety: implementations are safe to read from any thread, without allocation.
public interface VenueClock {

    /// The system clock: venue time is real time.
    VenueClock SYSTEM = new VenueClock() {
        @Override
        public long millis() {
            return RealTime.millis();
        }

        @Override
        public double rate() {
            return 1.0d;
        }

        @Override
        public void onAdjust(final Runnable listener) {
            // The system clock is never adjusted by the venue.
        }
    };

    /// A venue clock that reads a `java.time.Clock` at real speed (a fixed or offset clock in a
    /// unit test). It is never adjusted.
    ///
    /// @param clock the clock to read
    /// @return the venue clock
    static VenueClock of(final Clock clock) {
        return new VenueClock() {
            @Override
            public long millis() {
                return clock.millis();
            }

            @Override
            public double rate() {
                return 1.0d;
            }

            @Override
            public void onAdjust(final Runnable listener) {
                // Never adjusted.
            }
        };
    }

    /// Venue time in milliseconds since the epoch. Does not allocate.
    ///
    /// @return the venue's current time
    long millis();

    /// How many venue seconds pass per real second: 1 for real speed, 0 for a stopped clock.
    ///
    /// @return the speed factor, never negative
    double rate();

    /// Registers a listener called after the clock is moved or its speed changed (never for the
    /// system clock). Anything that has armed a real-time timer for a point in venue time
    /// re-arms it here.
    ///
    /// @param listener called on the adjusting thread
    void onAdjust(Runnable listener);

    /// Venue time in nanoseconds since the epoch, at millisecond resolution.
    ///
    /// @return the venue's current time
    default long nanos() {
        return millis() * 1_000_000L;
    }

    /// T-0606 (ADR 064): what this clock read, or reads, at a real instant, with the clock's settings as they are
    /// now (`venue = now − (real now − real) × rate`). A clock adjusted since moves the answer. Does not allocate.
    ///
    /// @param realEpochMillis a real instant, epoch milliseconds
    /// @return venue time then, epoch milliseconds
    default long venueMillisAt(final long realEpochMillis) {
        long realNow = RealTime.millis();
        long venueNow = millis();
        double rate = rate();
        long realAgo = realNow - realEpochMillis;
        return rate == 1.0d ? venueNow - realAgo : venueNow - (long) (realAgo * rate);
    }

    /// Venue time as an [Instant]. Allocates; not for the hot path.
    ///
    /// @return the venue's current time
    default Instant instant() {
        return Instant.ofEpochMilli(millis());
    }

    /// Converts a span of venue time into the real time it takes to pass.
    ///
    /// @param venueNanos a duration in venue time
    /// @return the real duration; `Long.MAX_VALUE` while the clock is stopped
    default long toRealNanos(final long venueNanos) {
        double rate = rate();
        if (rate == 1.0d || venueNanos <= 0L) {
            return Math.max(0L, venueNanos);
        }
        if (rate <= 0.0d) {
            return Long.MAX_VALUE;
        }
        double real = venueNanos / rate;
        return real >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) Math.ceil(real);
    }

    /// The real time until the venue clock reads `venueEpochMillis`.
    ///
    /// @param venueEpochMillis a point in venue time
    /// @return the real nanoseconds to wait, 0 if the point has passed, `Long.MAX_VALUE` while
    ///         the clock is stopped short of it
    default long realNanosUntil(final long venueEpochMillis) {
        long remainingMillis = venueEpochMillis - millis();
        if (remainingMillis <= 0L) {
            return 0L;
        }
        return toRealNanos(remainingMillis * 1_000_000L);
    }

    /// A `java.time.Clock` view of this clock in `zone`, for code written against that type.
    ///
    /// @param zone the zone the view reports
    /// @return the view
    default Clock asClock(final ZoneId zone) {
        final VenueClock self = this;
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return zone;
            }

            @Override
            public Clock withZone(final ZoneId other) {
                return self.asClock(other);
            }

            @Override
            public long millis() {
                return self.millis();
            }

            @Override
            public Instant instant() {
                return self.instant();
            }
        };
    }
}
