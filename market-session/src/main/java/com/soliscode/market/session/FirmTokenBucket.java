package com.soliscode.market.session;

/// Firm-level aggregate token bucket shared across all sessions belonging to the same firm
/// (Feature 027).
///
/// Thread safety: `.tryConsume(double)` and `.refund(double)` are `synchronized`
/// for thread safety across multiple session threads (T1) belonging to the same firm.
public final class FirmTokenBucket {

    private final double capacity;
    private final double refillPerSecond;
    private double tokens;
    private long lastRefillNanos;

    /// Creates a bucket initially filled to capacity.
    ///
    /// @param capacityArg maximum token capacity (also initial fill level)
    /// @param refillPerSecondArg tokens added per second
    public FirmTokenBucket(final double capacityArg, final double refillPerSecondArg) {
        this.capacity = capacityArg;
        this.refillPerSecond = refillPerSecondArg;
        this.tokens = capacityArg;
        this.lastRefillNanos = System.nanoTime();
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
        tokens = Math.min(capacity, tokens + weight);
    }

    private void refill() {
        long now = System.nanoTime();
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            double toAdd = elapsed * refillPerSecond / 1_000_000_000.0;
            tokens = Math.min(capacity, tokens + toAdd);
            lastRefillNanos = now;
        }
    }
}
