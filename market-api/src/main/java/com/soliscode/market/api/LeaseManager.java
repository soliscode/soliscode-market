/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Manages an exclusive lease for active-passive failover.
///
/// The fencing token is a monotonically increasing integer that increases
/// each time the lease changes hands. Operations guarded against split-brain
/// (writing to session SPSC queues, submitting synthetic stop commands) pass
/// the current fencing token. A stale token from a previous primary is rejected.
///
/// Thread safety: all methods are safe to call from any thread.
/// `isHeld()` and `currentFencingToken()` use cached state
/// and are non-blocking.
public interface LeaseManager {

    /// Attempts to acquire the lease.
    ///
    /// If the lease is free, acquires it and returns a new fencing token
    /// (strictly greater than any previously issued token). If the lease is
    /// held by another process, returns `-1`.
    ///
    /// @return the fencing token if acquired; `-1` if not
    long tryAcquire();

    /// Renews the lease with the given fencing token.
    ///
    /// Must be called at an interval strictly less than TTL / 2 to prevent
    /// lease expiry. If the token is stale (lease was lost and reacquired by
    /// another process), this method is a no-op.
    ///
    /// @param fencingToken the token returned by `tryAcquire()`
    void heartbeat(long fencingToken);

    /// Voluntarily releases the lease.
    ///
    /// Used for planned handoff. If the token is stale, this is a no-op.
    ///
    /// @param fencingToken the token returned by `tryAcquire()`
    void release(long fencingToken);

    /// Returns whether this process currently holds the lease.
    ///
    /// Non-blocking; uses cached local state. May briefly return `true`
    /// after the lease has been lost (heartbeat miss) -- the fencing token
    /// protocol prevents stale writes from being accepted.
    ///
    /// @return `true` if the lease is believed to be held
    boolean isHeld();

    /// Returns the current fencing token.
    ///
    /// Valid only when `isHeld()` returns `true`. The value
    /// is undefined when the lease is not held.
    ///
    /// @return the current fencing token
    long currentFencingToken();
}
