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
/// T-0159: the session- and firm-level caps now come from the shared,
/// mutable [RateLimitSettings] holder rather than fixed constructor
/// arguments, so a runtime reconfig is visible to every bucket this
/// factory has handed out (and every one it creates afterwards) without a
/// venue restart.
///
/// Thread safety: `.create(int, int)` is called from the QFJ acceptor
/// thread (single-threaded per session). The underlying
/// `FirmTokenBucketRegistry` uses [java.util.concurrent.ConcurrentHashMap]
/// and is safe for concurrent access if multiple sessions log on simultaneously.
public final class SessionRateLimitContextFactory {

    private final RateLimitSettings settings;
    private final int otrWindowSeconds;
    private final boolean otrEnabled;
    private final FirmTokenBucketRegistry firmBucketRegistry;
    private final boolean firmEnabled;
    private final boolean allowLazyFirmBuckets;

    /// Creates a factory bound to the shared runtime rate-limit settings.
    ///
    /// @param settingsArg shared mutable session/firm caps
    /// @param otrWindowSecondsArg OTR rolling window in seconds
    /// @param otrEnabledArg true to enable OTR monitoring
    /// @param firmBucketRegistryArg shared firm bucket registry
    /// @param firmEnabledArg true to enable firm-level limiting
    /// @param allowLazyFirmBucketsArg true to create firm buckets
    ///        on demand at logon
    public SessionRateLimitContextFactory(
            final RateLimitSettings settingsArg,
            final int otrWindowSecondsArg,
            final boolean otrEnabledArg,
            final FirmTokenBucketRegistry firmBucketRegistryArg,
            final boolean firmEnabledArg,
            final boolean allowLazyFirmBucketsArg) {
        this.settings = settingsArg;
        this.otrWindowSeconds = otrWindowSecondsArg;
        this.otrEnabled = otrEnabledArg;
        this.firmBucketRegistry = firmBucketRegistryArg;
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
        WeightedTokenBucket sessionBucket = new WeightedTokenBucket(
                settings::sessionCapacity,
                settings::sessionRefillPerSecond,
                settings::generation);

        OrderToTradeMonitor otrMonitor = otrEnabled
                ? new OrderToTradeMonitor(otrWindowSeconds, settings::generation)
                : null;

        // Ensure the firm bucket exists in the registry.
        if (firmEnabled && firmId > 0) {
            FirmTokenBucket existing = firmBucketRegistry.bucketFor(firmId);
            if (existing == null && allowLazyFirmBuckets) {
                firmBucketRegistry.register(firmId, newFirmBucket());
            }
        }

        return new SessionRateLimitContext(sessionBucket, otrMonitor);
    }

    /// Creates a firm bucket bound to the shared settings. Exposed so the
    /// eager firm-bucket population in `RateLimitConfiguration` builds
    /// buckets that observe the same live caps as the lazily-created ones.
    ///
    /// @return a fresh firm bucket reading the live firm caps
    public FirmTokenBucket newFirmBucket() {
        return new FirmTokenBucket(
                settings::firmCapacity,
                settings::firmRefillPerSecond,
                settings::generation);
    }
}
