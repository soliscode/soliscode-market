/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import com.soliscode.market.api.LeaseManager;

/// Wraps LeaseManager with lease key 'market/market-data/lease'.
///
/// Heartbeats on a background thread. Exposes isHeld() and
/// currentFencingToken() to gate acceptor startup and snapshot publishing.
/// In Topology A, uses an InMemoryLeaseManager (always held).
public class MarketDataLeaseHolder {

    private final LeaseManager leaseManager;
    @SuppressWarnings("UnusedVariable") // lease key, used once typed-key API lands on LeaseManager
    private final String leaseKey;

    /// Creates a lease holder wrapping the given lease manager.
    ///
    /// @param leaseManagerArg the underlying lease manager
    public MarketDataLeaseHolder(final LeaseManager leaseManagerArg) {
        this.leaseManager = leaseManagerArg;
        this.leaseKey = "market/market-data/lease";
    }

    /// Returns true if this instance currently holds the market data lease.
    ///
    /// @return true if the lease is held
    public boolean isHeld() {
        return leaseManager.isHeld();
    }

    /// Returns the current fencing token for lease-gated operations.
    ///
    /// @return the fencing token
    public long currentFencingToken() {
        return leaseManager.currentFencingToken();
    }

    /// Releases the lease. Called during planned handoff.
    public void release() {
        leaseManager.release(leaseManager.currentFencingToken());
    }
}
