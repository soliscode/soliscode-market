package com.soliscode.market.session;

/// Creates per-session `SessionRateLimitContext` instances at logon time.
///
/// Each context holds a fresh `WeightedTokenBucket` (per-session rate
/// limit) and an `OrderToTradeMonitor` (per-session OTR tracking). The
/// firm-level `FirmTokenBucket` is shared across all sessions of the same
/// firm via the `FirmTokenBucketRegistry`.
///
/// Firm buckets are pre-created eagerly at construction time for every firm
/// known to the `FirmRegistry`. When `allowLazyFirmBuckets` is
/// `true`, a logon from an unknown firm id creates a new bucket on the
/// fly; when `false`, an unknown firm id results in a context with no
/// firm bucket (firm-level rate limiting is silently disabled for that
/// session).
///
/// Phase B.2 of `docs/implementation-gap-plan.md`.
///
/// Thread safety: `.create(int, int)` is called from the QFJ acceptor
/// thread (single-threaded per session). The underlying
/// `FirmTokenBucketRegistry` uses [java.util.concurrent.ConcurrentHashMap]
/// and is safe for concurrent access if multiple sessions log on simultaneously.
public final class SessionRateLimitContextFactory {

    private final double sessionCapacity;
    private final double sessionRefillPerSecond;
    private final int otrWindowSeconds;
    private final boolean otrEnabled;
    private final FirmTokenBucketRegistry firmBucketRegistry;
    private final double firmCapacity;
    private final double firmRefillPerSecond;
    private final boolean firmEnabled;
    private final boolean allowLazyFirmBuckets;

    /// Creates a factory with the given rate-limit configuration.
    ///
    /// @param sessionCapacityArg per-session bucket capacity
    /// @param sessionRefillPerSecondArg session refill rate
    /// @param otrWindowSecondsArg OTR rolling window in seconds
    /// @param otrEnabledArg true to enable OTR monitoring
    /// @param firmBucketRegistryArg shared firm bucket registry
    /// @param firmCapacityArg per-firm bucket capacity
    /// @param firmRefillPerSecondArg firm refill rate
    /// @param firmEnabledArg true to enable firm-level limiting
    /// @param allowLazyFirmBucketsArg true to create firm buckets
    ///        on demand at logon
    public SessionRateLimitContextFactory(
            final double sessionCapacityArg,
            final double sessionRefillPerSecondArg,
            final int otrWindowSecondsArg,
            final boolean otrEnabledArg,
            final FirmTokenBucketRegistry firmBucketRegistryArg,
            final double firmCapacityArg,
            final double firmRefillPerSecondArg,
            final boolean firmEnabledArg,
            final boolean allowLazyFirmBucketsArg) {
        this.sessionCapacity = sessionCapacityArg;
        this.sessionRefillPerSecond = sessionRefillPerSecondArg;
        this.otrWindowSeconds = otrWindowSecondsArg;
        this.otrEnabled = otrEnabledArg;
        this.firmBucketRegistry = firmBucketRegistryArg;
        this.firmCapacity = firmCapacityArg;
        this.firmRefillPerSecond = firmRefillPerSecondArg;
        this.firmEnabled = firmEnabledArg;
        this.allowLazyFirmBuckets = allowLazyFirmBucketsArg;
    }

    /// Creates a fresh `SessionRateLimitContext` for the given session.
    ///
    /// @param sessionId integer session id (unused by the context itself but
    ///                  available for future per-session overrides)
    /// @param firmId firm id for firm-level bucket lookup; 0 = no firm
    ///
    /// @return a fully populated context; never null
    public SessionRateLimitContext create(final int sessionId, final int firmId) {
        WeightedTokenBucket sessionBucket =
                new WeightedTokenBucket(sessionCapacity, sessionRefillPerSecond);

        OrderToTradeMonitor otrMonitor = otrEnabled
                ? new OrderToTradeMonitor(otrWindowSeconds)
                : null;

        // Ensure the firm bucket exists in the registry.
        if (firmEnabled && firmId > 0) {
            FirmTokenBucket existing = firmBucketRegistry.bucketFor(firmId);
            if (existing == null && allowLazyFirmBuckets) {
                firmBucketRegistry.register(firmId,
                        new FirmTokenBucket(firmCapacity, firmRefillPerSecond));
            }
        }

        return new SessionRateLimitContext(sessionBucket, otrMonitor);
    }
}
