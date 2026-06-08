package com.soliscode.market.session;

import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/// Firm-level aggregate token bucket shared across all sessions belonging to the same firm
/// (Feature 027).
///
/// Thread safety: `.tryConsume(double)` and `.refund(double)` are `synchronized`
/// for thread safety across multiple session threads (T1) belonging to the same firm.
///
/// T-0159: like [WeightedTokenBucket], the caps are read live via supplier
/// functions so a runtime reconfig through [RateLimitSettings] applies
/// without rebuilding the firm bucket; a generation counter triggers a
/// refill to the new capacity the first time a reconfig is observed. The
/// legacy `(capacity, refill)` constructor (constant suppliers, fixed
/// generation) preserves the original behaviour for unit tests.
public final class FirmTokenBucket {

    private final DoubleSupplier capacityFn;
    private final DoubleSupplier refillPerSecondFn;
    private final LongSupplier generationFn;
    private double tokens;
    private long lastRefillNanos;
    private long seenGeneration;

    /// Creates a bucket with fixed caps, initially filled to capacity.
    ///
    /// @param capacityArg maximum token capacity (also initial fill level)
    /// @param refillPerSecondArg tokens added per second
    public FirmTokenBucket(final double capacityArg, final double refillPerSecondArg) {
        this(() -> capacityArg, () -> refillPerSecondArg, () -> 0L);
    }

    /// Creates a bucket whose caps are read live from the given suppliers,
    /// initially filled to the current capacity.
    ///
    /// @param capacityFnArg supplies the current capacity
    /// @param refillPerSecondFnArg supplies the current refill rate
    /// @param generationFnArg supplies the current reconfig generation
    public FirmTokenBucket(final DoubleSupplier capacityFnArg,
                           final DoubleSupplier refillPerSecondFnArg,
                           final LongSupplier generationFnArg) {
        this.capacityFn = capacityFnArg;
        this.refillPerSecondFn = refillPerSecondFnArg;
        this.generationFn = generationFnArg;
        this.tokens = capacityFnArg.getAsDouble();
        this.lastRefillNanos = System.nanoTime();
        this.seenGeneration = generationFnArg.getAsLong();
    }

    /// Attempts to consume `weight` tokens.
    ///
    /// @param weight token weight of the message
    ///
    /// @return `true` if tokens were available and consumed; `false` if insufficient
    public synchronized boolean tryConsume(final double weight) {
        refill();
        if (tokens >= weight) {
            tokens -= weight;
            return true;
        }
        return false;
    }

    /// Refunds `weight` tokens (called when a downstream check rejects after this bucket
    /// already consumed).
    ///
    /// @param weight token weight to refund
    public synchronized void refund(final double weight) {
        tokens = Math.min(capacityFn.getAsDouble(), tokens + weight);
    }

    private void refill() {
        long gen = generationFn.getAsLong();
        double capacity = capacityFn.getAsDouble();
        if (gen != seenGeneration) {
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
