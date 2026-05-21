package com.soliscode.market.api;

import java.util.ArrayDeque;

/// Pluggable auction uncrossing algorithm. Feature 016.
///
/// Called by `AuctionManager` when the instrument transitions to an
/// uncrossing phase (OPENING_AUCTION, CLOSING_AUCTION, INTRADAY_AUCTION).
/// The strategy computes the single execution price that maximizes volume
/// and produces the resulting fill set.
///
/// Thread safety: implementations are stateless and may be shared across
/// instruments. All mutable state for a specific auction is returned in the
/// `AuctionResult`.
public interface AuctionStrategy {

    /// Computes the uncrossing price and fill set for the given order book state.
    ///
    /// The strategy receives read-only access to the bid and ask sides via
    /// their `SortedLongKeyMap` structures. It must not modify either side.
    /// The matching layer applies the returned fills via synthetic commands after
    /// this method returns.
    ///
    /// Allocation note: implementations are permitted to allocate an
    /// `AuctionResult` per call. Auctions are infrequent and not on the
    /// per-order hot path.
    ///
    /// @param bids read-only view of the bid side; key = Long.MAX_VALUE - price
    /// @param asks read-only view of the ask side; key = price
    /// @param referencePrice last-trade or last-auction price used for tie-breaking; 0 if unavailable
    ///
    /// @return the auction result; `AuctionResult.hasCrossing()` is false when the book
    ///         has no crossing (no fills produced)
    AuctionResult uncross(
            SortedLongKeyMap<ArrayDeque<?>> bids,
            SortedLongKeyMap<ArrayDeque<?>> asks,
            long referencePrice);
}
