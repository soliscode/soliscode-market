/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// Counts a session's throttled messages in a rolling window of whole seconds, for disconnection
/// on sustained breach (Feature 027 Rule RL-18).
///
/// A ring of one-second slots, sized to the window. A change of the window's length takes effect
/// at the next record, keeping the counts of the seconds that still fall within the new window.
///
/// Single-threaded: used only from the session layer's poller thread.
public final class BreachCounter {

    private static final long NANOS_PER_SECOND = 1_000_000_000L;

    private long[] slots;
    private long lastSecond;
    private int current;

    /// Creates an empty counter for a window of `windowSeconds`.
    ///
    /// @param windowSeconds the window, at least 1
    public BreachCounter(final int windowSeconds) {
        this.slots = new long[Math.max(1, windowSeconds)];
        this.lastSecond = System.nanoTime() / NANOS_PER_SECOND;
    }

    /// Records one throttled message and returns whether the window now holds more than
    /// `maxThrottled`, when disconnection is on.
    ///
    /// @param nowNanos the time, `System.nanoTime()`
    /// @param enabled whether disconnection is on
    /// @param maxThrottled the throttled messages allowed in the window
    /// @param windowSeconds the window, seconds
    /// @return whether the limit is passed
    public boolean recordAndCheck(final long nowNanos, final boolean enabled, final int maxThrottled,
                                  final int windowSeconds) {
        resize(Math.max(1, windowSeconds), nowNanos);
        advance(nowNanos);
        slots[current]++;
        return enabled && total() > maxThrottled;
    }

    /// Returns the throttled messages counted in the window now.
    ///
    /// @param nowNanos the time, `System.nanoTime()`
    /// @return the count
    public long count(final long nowNanos) {
        advance(nowNanos);
        return total();
    }

    /// Empties the counter.
    public void clear() {
        java.util.Arrays.fill(slots, 0L);
        lastSecond = System.nanoTime() / NANOS_PER_SECOND;
        current = 0;
    }

    private long total() {
        long sum = 0;
        for (final long s : slots) {
            sum += s;
        }
        return sum;
    }

    private void advance(final long nowNanos) {
        long second = nowNanos / NANOS_PER_SECOND;
        long delta = second - lastSecond;
        if (delta <= 0) {
            return;
        }
        long steps = Math.min(delta, slots.length);
        for (long i = 0; i < steps; i++) {
            current = (current + 1) % slots.length;
            slots[current] = 0;
        }
        lastSecond = second;
    }

    private void resize(final int windowSeconds, final long nowNanos) {
        if (windowSeconds == slots.length) {
            return;
        }
        advance(nowNanos);
        long[] resized = new long[windowSeconds];
        int keep = Math.min(windowSeconds, slots.length);
        // the most recent `keep` seconds, newest last
        for (int i = 0; i < keep; i++) {
            int from = Math.floorMod(current - (keep - 1 - i), slots.length);
            resized[i] = slots[from];
        }
        slots = resized;
        current = keep - 1;
    }
}
