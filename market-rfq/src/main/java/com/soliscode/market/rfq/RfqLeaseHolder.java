/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.LeaseManager;

/// Manages the RFQ-layer lease for primary/standby coordination.
///
/// In Topology A: wraps InMemoryLeaseManager (always held).
/// In Topology B/C: wraps EtcdLeaseManager with lease key
/// `market/rfq/lease/shard-N`.
///
/// Heartbeats on a dedicated background thread. Exposes `isHeld()`
/// and `currentFencingToken()` for the RfqEngine consumer thread.
///
/// Thread safety: `isHeld()` and `currentFencingToken()` read
/// volatile state from the underlying LeaseManager. `heartbeat()` and
/// `tryAcquire()` are called from distinct threads but the LeaseManager
/// contract guarantees thread-safety for all methods.
public class RfqLeaseHolder {

    private final LeaseManager leaseManager;
    private volatile long fencingToken = -1;

    /// Creates a lease holder wrapping the given lease manager.
    ///
    /// @param leaseManagerArg the underlying lease manager
    public RfqLeaseHolder(final LeaseManager leaseManagerArg) {
        this.leaseManager = leaseManagerArg;
    }

    /// Returns whether the lease is currently held.
    ///
    /// @return `true` if the lease is held
    public boolean isHeld() {
        return leaseManager.isHeld();
    }

    /// Returns the current fencing token, or -1 if no lease is held.
    ///
    /// @return the fencing token
    public long currentFencingToken() {
        return leaseManager.currentFencingToken();
    }

    /// Called on a background heartbeat thread.
    public void heartbeat() {
        if (fencingToken >= 0) {
            leaseManager.heartbeat(fencingToken);
        }
    }

    /// Attempts to acquire the lease.
    ///
    /// @return the fencing token if acquired, or -1 on failure
    public long tryAcquire() {
        long token = leaseManager.tryAcquire();
        if (token >= 0) {
            this.fencingToken = token;
        }
        return token;
    }

    /// Releases the currently held lease, if any.
    public void release() {
        if (fencingToken >= 0) {
            leaseManager.release(fencingToken);
            fencingToken = -1;
        }
    }
}
