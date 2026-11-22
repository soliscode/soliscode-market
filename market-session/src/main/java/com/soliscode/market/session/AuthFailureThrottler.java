/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.jspecify.annotations.Nullable;

/// Tracks authentication failures per SenderCompID and locks it out after a threshold (Rule S-09).
///
/// A SenderCompID is locked out once it fails `threshold` times within `window` of its first
/// failure. The lockout lasts `lockout`, then its count starts again. A failure after the window
/// has passed starts a new count. A successful authentication clears the count. While a
/// SenderCompID is locked out, its Logons are refused without checking the password, and those
/// refusals neither count nor extend the lockout.
///
/// `unlock` clears a lockout before it expires (no admin endpoint calls it yet).
///
/// Thread safety: thread-safe. Each SenderCompID's state changes atomically
/// (`ConcurrentHashMap.compute`).
public final class AuthFailureThrottler {

    private final int lockoutThreshold;
    private final long windowNanos;
    private final long lockoutNanos;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, State> states = new ConcurrentHashMap<>();

    /// One SenderCompID's failures: the count, when the first of them happened, whether it is locked
    /// out, and until when.
    private record State(int count, long firstFailureNanos, boolean locked, long lockedUntilNanos) { }

    /// Creates a throttler with the given threshold, window and lockout, on the system's
    /// monotonic clock.
    ///
    /// @param lockoutThresholdArg failures within the window that lock the SenderCompID out
    /// @param windowArg           how long after the first failure the later ones count with it
    /// @param lockoutArg          how long a lockout lasts
    public AuthFailureThrottler(final int lockoutThresholdArg, final Duration windowArg, final Duration lockoutArg) {
        this(lockoutThresholdArg, windowArg, lockoutArg, System::nanoTime);
    }

    /// Creates a throttler on the given clock (tests).
    ///
    /// @param lockoutThresholdArg failures within the window that lock the SenderCompID out
    /// @param windowArg           how long after the first failure the later ones count with it
    /// @param lockoutArg          how long a lockout lasts
    /// @param nanoClockArg        a monotonic clock, in nanoseconds
    public AuthFailureThrottler(final int lockoutThresholdArg, final Duration windowArg, final Duration lockoutArg,
            final LongSupplier nanoClockArg) {
        if (lockoutThresholdArg < 1) {
            throw new IllegalArgumentException("lockoutThreshold must be >= 1; got " + lockoutThresholdArg);
        }
        this.lockoutThreshold = lockoutThresholdArg;
        this.windowNanos = windowArg.toNanos();
        this.lockoutNanos = lockoutArg.toNanos();
        this.nanoClock = nanoClockArg;
    }

    /// Records an authentication failure for the given SenderCompID.
    ///
    /// @param senderCompId the FIX SenderCompID that failed authentication
    public void recordFailure(final String senderCompId) {
        long now = nanoClock.getAsLong();
        states.compute(senderCompId, (id, state) -> {
            State current = live(state, now);
            if (current != null && current.locked()) {
                return current;
            }
            int count = current != null ? current.count() + 1 : 1;
            long first = current != null ? current.firstFailureNanos() : now;
            boolean locked = count >= lockoutThreshold;
            return new State(count, first, locked, locked ? now + lockoutNanos : 0L);
        });
    }

    /// Clears the failure count for the given SenderCompID after a successful authentication.
    ///
    /// @param senderCompId the FIX SenderCompID that authenticated successfully
    public void recordSuccess(final String senderCompId) {
        states.remove(senderCompId);
    }

    /// Returns whether the given SenderCompID is locked out now.
    ///
    /// @param senderCompId the FIX SenderCompID to check
    /// @return `true` if locked out
    public boolean isLockedOut(final String senderCompId) {
        long now = nanoClock.getAsLong();
        State state = states.computeIfPresent(senderCompId, (id, s) -> live(s, now));
        return state != null && state.locked();
    }

    /// Unlocks the given SenderCompID, clearing its failure count.
    ///
    /// @param senderCompId the FIX SenderCompID to unlock
    public void unlock(final String senderCompId) {
        states.remove(senderCompId);
    }

    /// Returns the failures counted for the given SenderCompID now: 0 when none are, or when its
    /// window or lockout has passed.
    ///
    /// @param senderCompId the FIX SenderCompID to query
    /// @return the failure count
    public int failureCount(final String senderCompId) {
        long now = nanoClock.getAsLong();
        State state = states.computeIfPresent(senderCompId, (id, s) -> live(s, now));
        return state != null ? state.count() : 0;
    }

    /// The state as it stands at `now`: `null` once its lockout has ended, or, when not locked out,
    /// once its window has passed.
    private @Nullable State live(final @Nullable State state, final long now) {
        if (state == null) {
            return null;
        }
        if (state.locked()) {
            return now - state.lockedUntilNanos() < 0 ? state : null;
        }
        return now - state.firstFailureNanos() < windowNanos ? state : null;
    }
}
