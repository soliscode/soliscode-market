/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicBoolean;

/// Shared open/closed flag for the market.
///
/// Set by the TradingScheduler (in `market-app`); read by `PreTradeValidator`
/// at each order submission.
///
/// Thread safety: thread-safe (uses `AtomicBoolean`).
public final class MarketStateManager {

    private final AtomicBoolean open = new AtomicBoolean(false);

    /// Creates a market state manager in the closed state.
    public MarketStateManager() {}

    /// Opens the market. Called by TradingScheduler at market open time.
    public void open()  { open.set(true); }

    /// Closes the market. Called by TradingScheduler at market close time.
    public void close() { open.set(false); }

    /// Returns `true` if the market is currently open.
    /// Read by session threads (T1) on each order submission.
    ///
    /// @return `true` if the market is open
    public boolean isOpen() { return open.get(); }
}
