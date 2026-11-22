/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/// Per-session continuous fractional token bucket for message rate limiting (Feature 027 Rule RL-1).
///
/// Single-threaded: used only from the session layer's poller thread.
///
/// The capacity and refill rate are read from suppliers whenever the bucket generation they come
/// with changes (Rule RL-19). A change keeps the bucket's tokens, capped at the new capacity: the
/// bucket accrues at the old settings up to when the change was made, and at the new ones from
/// then on. It never refills the bucket; [#reset] does, at logon, at a switch from off to on, and
/// at a test reset. Of several changes between two uses, only the last one's time is known.
public final class WeightedTokenBucket {

    private static final double NANOS_PER_SECOND = 1_000_000_000.0;

    private final DoubleSupplier capacityFn;
    private final DoubleSupplier refillPerSecondFn;
    private final LongSupplier generationFn;
    private final LongSupplier changedAtFn;
    private double capacity;
    private double refillPerSecond;
    private double tokens;
    private long lastRefillNanos;
    private long seenGeneration;

    /// Creates a token bucket with fixed settings, filled to capacity.
    ///
    /// @param capacityArg maximum token capacity (also initial fill)
    /// @param refillPerSecondArg tokens added per second
    public WeightedTokenBucket(final double capacityArg, final double refillPerSecondArg) {
        this(() -> capacityArg, () -> refillPerSecondArg, () -> 0L, System::nanoTime);
    }

    /// Creates a token bucket whose settings are read from the given suppliers when the
    /// generation changes, filled to the current capacity.
    ///
    /// @param capacityFnArg supplies the current capacity
    /// @param refillPerSecondFnArg supplies the current refill rate
    /// @param generationFnArg supplies the bucket generation
    /// @param changedAtFnArg supplies when the settings last changed, `System.nanoTime()`
    public WeightedTokenBucket(final DoubleSupplier capacityFnArg,
                               final DoubleSupplier refillPerSecondFnArg,
                               final LongSupplier generationFnArg,
                               final LongSupplier changedAtFnArg) {
        this.capacityFn = capacityFnArg;
        this.refillPerSecondFn = refillPerSecondFnArg;
        this.generationFn = generationFnArg;
        this.changedAtFn = changedAtFnArg;
        this.seenGeneration = generationFnArg.getAsLong();
        this.capacity = capacityFnArg.getAsDouble();
        this.refillPerSecond = refillPerSecondFnArg.getAsDouble();
        this.tokens = capacity;
        this.lastRefillNanos = System.nanoTime();
    }

    /// Attempts to consume `weight` tokens.
    ///
    /// @param weight token weight of the message
    /// @return `true` if tokens were available and consumed; `false` if insufficient
    public boolean tryConsume(final double weight) {
        refill();
        if (tokens >= weight) {
            tokens -= weight;
            return true;
        }
        return false;
    }

    /// Fills the bucket to its current capacity.
    public void reset() {
        applySettingsIfChanged();
        tokens = capacity;
        lastRefillNanos = System.nanoTime();
    }

    /// Returns the tokens the bucket holds now.
    ///
    /// @return the tokens
    public double tokens() {
        refill();
        return tokens;
    }

    /// Returns the bucket's current capacity.
    ///
    /// @return the capacity
    public double capacity() {
        applySettingsIfChanged();
        return capacity;
    }

    /// Returns the bucket fill as a percentage of capacity (100 = full).
    ///
    /// @return the percentage
    public double utilizationPct() {
        refill();
        return capacity > 0.0 ? (tokens / capacity) * 100.0 : 0.0;
    }

    private void applySettingsIfChanged() {
        long gen = generationFn.getAsLong();
        if (gen == seenGeneration) {
            return;
        }
        // The change was made some time before this first use after it: up to then the bucket accrues
        // at the old settings, and from then at the new ones (the caller's refill does the rest).
        long now = System.nanoTime();
        long changedAt = changedAtFn.getAsLong();
        accrue(changedAt - now < 0 ? changedAt : now);
        seenGeneration = gen;
        capacity = capacityFn.getAsDouble();
        refillPerSecond = refillPerSecondFn.getAsDouble();
        tokens = Math.min(tokens, capacity);
    }

    private void refill() {
        applySettingsIfChanged();
        accrue(System.nanoTime());
    }

    private void accrue(final long now) {
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            tokens = Math.min(capacity, tokens + elapsed * refillPerSecond / NANOS_PER_SECOND);
            lastRefillNanos = now;
        }
    }
}
