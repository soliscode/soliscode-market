package com.soliscode.market.session;

import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/// Per-session continuous fractional token bucket for message rate limiting (Feature 027).
///
/// Single-threaded — used exclusively by the session thread (T1). No synchronization.
///
/// Created at Logon (filled to capacity), discarded at Logout.
///
/// T-0159: the capacity and refill rate are read live via supplier
/// functions rather than captured as `final` fields, so a runtime
/// reconfig through [RateLimitSettings] takes effect on the next
/// message without rebuilding the bucket. A generation counter from the
/// settings holder lets the bucket refill itself to the new capacity the
/// first time it observes a reconfig — see [RateLimitSettings] for why.
/// The legacy `(capacity, refill)` constructor is preserved for unit
/// tests and binds constant suppliers with a fixed generation, so its
/// behaviour is unchanged.
public final class WeightedTokenBucket {

    private final DoubleSupplier capacityFn;
    private final DoubleSupplier refillPerSecondFn;
    private final LongSupplier generationFn;
    private double tokens;
    private long lastRefillNanos;
    private long seenGeneration;
    private boolean warningFiredThisCycle;

    /// Creates a token bucket with fixed caps, filled to capacity.
    ///
    /// @param capacityArg maximum token capacity (also initial fill)
    /// @param refillPerSecondArg tokens added per second
    public WeightedTokenBucket(final double capacityArg, final double refillPerSecondArg) {
        this(() -> capacityArg, () -> refillPerSecondArg, () -> 0L);
    }

    /// Creates a token bucket whose caps are read live from the given
    /// suppliers, filled to the current capacity.
    ///
    /// @param capacityFnArg supplies the current capacity
    /// @param refillPerSecondFnArg supplies the current refill rate
    /// @param generationFnArg supplies the current reconfig generation
    public WeightedTokenBucket(final DoubleSupplier capacityFnArg,
                               final DoubleSupplier refillPerSecondFnArg,
                               final LongSupplier generationFnArg) {
        this.capacityFn = capacityFnArg;
        this.refillPerSecondFn = refillPerSecondFnArg;
        this.generationFn = generationFnArg;
        this.tokens = capacityFnArg.getAsDouble();
        this.lastRefillNanos = System.nanoTime();
        this.seenGeneration = generationFnArg.getAsLong();
        this.warningFiredThisCycle = false;
    }

    /// Attempts to consume `weight` tokens.
    ///
    /// @param weight token weight of the message
    ///
    /// @return `true` if tokens were available and consumed; `false` if insufficient
    public boolean tryConsume(final double weight) {
        refill();
        if (tokens >= weight) {
            tokens -= weight;
            return true;
        }
        return false;
    }

    /// Refunds `weight` tokens (called when firm-level bucket
    /// rejects after session bucket already consumed).
    ///
    /// @param weight token weight to refund
    public void refund(final double weight) {
        tokens = Math.min(capacityFn.getAsDouble(), tokens + weight);
    }

    /// Returns the current utilization percentage (0-100), where
    /// 100% means the bucket is full. Lower values indicate higher
    /// utilization.
    ///
    /// @return the utilization percentage
    public double utilizationPct() {
        refill();
        return (tokens / capacityFn.getAsDouble()) * 100.0;
    }

    /// Returns `true` if the bucket utilization has fallen below
    /// `thresholdPct` and a warning has not yet been sent this
    /// cycle. Marks the warning as fired.
    ///
    /// @param thresholdPct utilization percentage threshold (0-100)
    /// @return `true` if the warning should be fired
    public boolean shouldFireWarning(final double thresholdPct) {
        if (!warningFiredThisCycle && utilizationPct()
                < thresholdPct) {
            warningFiredThisCycle = true;
            return true;
        }
        if (utilizationPct()
                >= thresholdPct) {
            warningFiredThisCycle = false;
        }
        return false;
    }

    /// Returns whether a warning has already been sent in the
    /// current low-utilization cycle.
    ///
    /// @return `true` if the warning has been fired
    public boolean isWarningFiredThisCycle() {
        return warningFiredThisCycle;
    }

    private void refill() {
        long gen = generationFn.getAsLong();
        double capacity = capacityFn.getAsDouble();
        if (gen != seenGeneration) {
            // A runtime reconfig happened: hand out a pristine bucket at
            // the new capacity so the new caps enforce immediately and
            // deterministically.
            tokens = capacity;
            seenGeneration = gen;
            lastRefillNanos = System.nanoTime();
            return;
        }
        long now = System.nanoTime();
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            double toAdd = elapsed * refillPerSecondFn.getAsDouble() / 1_000_000_000.0;
            tokens = Math.min(capacity, tokens + toAdd);
            lastRefillNanos = now;
        }
    }
}
