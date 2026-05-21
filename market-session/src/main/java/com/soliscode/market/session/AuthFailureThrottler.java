package com.soliscode.market.session;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/// Tracks consecutive authentication failures per SenderCompID and enforces lockout after
/// a configurable threshold (Rule S-09).
///
/// Lockout is cleared by admin `POST /admin/sessions/{compId`/unlock} or programmatically
/// via `.unlock(String)`.
///
/// Thread safety: thread-safe (`ConcurrentHashMap`).
public final class AuthFailureThrottler {

    private final int lockoutThreshold;
    private final ConcurrentHashMap<String, AtomicInteger> failureCounts = new ConcurrentHashMap<>();

    /// Creates a throttler with the given lockout threshold.
    ///
    /// @param lockoutThresholdArg number of consecutive failures before the SenderCompID is locked out
    public AuthFailureThrottler(final int lockoutThresholdArg) {
        this.lockoutThreshold = lockoutThresholdArg;
    }

    /// Records an authentication failure for the given SenderCompID.
    ///
    /// @param senderCompId the FIX SenderCompID that failed authentication
    public void recordFailure(final String senderCompId) {
        failureCounts.computeIfAbsent(senderCompId, k -> new AtomicInteger(0))
                     .incrementAndGet();
    }

    /// Resets the failure count for the given SenderCompID after a successful authentication.
    ///
    /// @param senderCompId the FIX SenderCompID that authenticated successfully
    public void recordSuccess(final String senderCompId) {
        failureCounts.remove(senderCompId);
    }

    /// Returns `true` if the given SenderCompID is currently locked out (failure count
    /// has reached or exceeded the threshold).
    ///
    /// @param senderCompId the FIX SenderCompID to check
    /// @return `true` if locked out
    public boolean isLockedOut(final String senderCompId) {
        AtomicInteger count = failureCounts.get(senderCompId);
        return count != null && count.get() >= lockoutThreshold;
    }

    /// Unlocks the given SenderCompID, resetting the failure counter.
    /// Called by the admin REST endpoint.
    ///
    /// @param senderCompId the FIX SenderCompID to unlock
    public void unlock(final String senderCompId) {
        failureCounts.remove(senderCompId);
    }

    /// Returns the current failure count for the given SenderCompID, or 0 if no failures recorded.
    ///
    /// @param senderCompId the FIX SenderCompID to query
    /// @return the consecutive failure count
    public int failureCount(final String senderCompId) {
        AtomicInteger count = failureCounts.get(senderCompId);
        return count != null ? count.get() : 0;
    }
}
