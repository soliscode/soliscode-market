/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// The result of an auction uncrossing computation. Returned by AuctionStrategy.uncross().
///
/// Implementations in market-matching pre-allocate one instance per instrument
/// and call `reset()` before each uncross. This keeps the auction path
/// allocation-free for the matching thread.
public interface AuctionResult {

    /// Returns true if the uncrossing found at least one crossing (fills will be produced).
    ///
    /// @return `true` if at least one fill pair was produced
    boolean hasCrossing();

    /// The single execution price determined by the strategy; 0 if no crossing.
    ///
    /// @return the execution price, or 0
    long executionPrice();

    /// The total quantity matched at the execution price.
    ///
    /// @return the matched quantity
    long matchedQuantity();

    /// Number of individual fill pairs produced.
    ///
    /// @return the fill count
    int fillCount();

    /// Returns the buy orderId for the fill at the given index.
    ///
    /// @param index 0-based fill index; must be in range [0, fillCount())
    /// @return the buy-side order ID
    long buyOrderId(int index);

    /// Returns the sell orderId for the fill at the given index.
    ///
    /// @param index 0-based fill index; must be in range [0, fillCount())
    /// @return the sell-side order ID
    long sellOrderId(int index);

    /// Returns the fill quantity for the fill at the given index.
    ///
    /// @param index 0-based fill index
    /// @return the fill quantity
    long fillQuantity(int index);
}
