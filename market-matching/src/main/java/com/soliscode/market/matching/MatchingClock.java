/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// ADR 041 (T-0092) — the time the matching engine reads for everything that changes its state or
/// reaches a participant: the freeze and refusal gates, the circuit breaker, the entry time of a
/// resting order, peg or stop, and the execution timestamp of an event.
///
/// Outside a cluster it is the process's `System.nanoTime()`, as before. In an Aeron Cluster it is
/// the log timestamp of the message being applied, which is the same on every member, so that every
/// member makes the same decisions and emits the same events. Local measurements (latency taps,
/// standby lag, snapshot scheduling) do not go through it.
///
/// Thread safety: read on the matching thread only.
@FunctionalInterface
public interface MatchingClock {

    /// The time, in nanoseconds.
    ///
    /// @return the time; only differences between two readings, and comparisons with deadlines in
    ///         the same clock, are meaningful
    long nanos();

    /// The process clock, `System.nanoTime()`.
    ///
    /// @return the clock
    static MatchingClock system() {
        return ProcessClock.INSTANCE;
    }

    /// T-0606 (ADR 064, section 1): the time stamped on a fill, in nanoseconds since the epoch (real time,
    /// not the venue's). In a cluster it is [#nanos()], the log entry's time, which is epoch time; the
    /// process clock answers from the wall clock, since `System.nanoTime()` has no epoch.
    ///
    /// @return epoch nanoseconds
    default long epochNanos() {
        return nanos();
    }

    /// The process clock: `System.nanoTime()` for what it times, the wall clock for [#epochNanos()].
    final class ProcessClock implements MatchingClock {

        /// The one instance.
        static final ProcessClock INSTANCE = new ProcessClock();

        private ProcessClock() {
        }

        @Override
        public long nanos() {
            return System.nanoTime();
        }

        @Override
        public long epochNanos() {
            return com.soliscode.market.api.RealTime.millis() * 1_000_000L;
        }
    }
}
