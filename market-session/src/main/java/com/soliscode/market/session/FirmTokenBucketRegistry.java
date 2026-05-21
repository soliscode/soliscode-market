package com.soliscode.market.session;

import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

/// Registry of per-firm token buckets (Feature 027).
///
/// Populated at startup before any session threads start; entries never removed after startup.
/// Session threads call `.bucketFor(int)` on every order message — reads via non-blocking
/// `ConcurrentHashMap.get(Object)`.
///
/// Thread safety: thread-safe (`ConcurrentHashMap`).
public final class FirmTokenBucketRegistry {

    private final ConcurrentHashMap<Integer, FirmTokenBucket> buckets = new ConcurrentHashMap<>();

    /// Creates an empty registry.
    public FirmTokenBucketRegistry() {}

    /// Returns the `FirmTokenBucket` for the given firmId, or `null` if no firm-level
    /// rate limit is configured for this firm.
    ///
    /// @param firmId the firm identifier
    /// @return the bucket, or `null` if not configured
    public @Nullable FirmTokenBucket bucketFor(final int firmId) {
        return buckets.get(firmId);
    }

    /// Registers a bucket for the given firmId at startup.
    /// Must not be called after session threads have started.
    ///
    /// @param firmId the firm identifier
    /// @param bucket the token bucket to register
    public void register(final int firmId, final FirmTokenBucket bucket) {
        buckets.put(firmId, bucket);
    }
}
