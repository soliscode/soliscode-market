/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Callback fired by the matching layer when a fill is successfully busted post-settlement.
/// Feature 022 × Feature 029 crossover.
///
/// Wired by `market-app`; the matching layer fires it without knowing the business date.
@FunctionalInterface
public interface BustEventListener {

    /// Called on the matching thread immediately after a fill has been busted.
    ///
    /// @param fillId fill ID that was busted (same value as TradeReportID / tag 1003)
    /// @param fillPrice original fill price (fixed-point × 10,000)
    /// @param fillQty original fill quantity
    void onBustedFill(long fillId, long fillPrice, long fillQty);
}
