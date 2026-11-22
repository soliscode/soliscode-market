/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Read-only view of per-instrument trading state for session-layer consumers. Feature 016.
///
/// In Topology A (single process), the implementation delegates directly to
/// `SessionTradingStateCache`. In Topology B/C, the implementation reads from a
/// VarHandle-mapped shared-memory region written by the matching layer.
///
/// Thread safety: all implementations must be safe for concurrent reads
/// from multiple session threads.
public interface MarketStateStore {

    /// Returns the current trading state for the given instrument.
    ///
    /// Returns `TradingState.CONTINUOUS` if the instrument is not
    /// found (safe default for development deployments where the trading
    /// schedule is not configured).
    ///
    /// @param instrumentId the integer instrument identifier
    ///
    /// @return the current trading state; never null
    TradingState getState(int instrumentId);
}
