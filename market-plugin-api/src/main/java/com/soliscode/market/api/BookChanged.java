/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;

/// A book-changed event sent from the matching layer to the market data layer.
///
/// Carries a depth snapshot for one instrument after each book-changing operation.
/// Bid prices are ordered best-first (descending); ask prices are ordered best-first
/// (ascending). Implementations may be flyweights or POJOs.
@NullMarked
public interface BookChanged {

    /// Per-instrument monotonic sequence number, shared with `BookDelta` events
    /// for the same instrument so subscribers see a strictly monotonic, gap-free
    /// sequence across both event types. Default implementation returns `0` for
    /// callers that do not track sequencing.
    ///
    /// @return the per-instrument sequence number
    default long sequenceNumber() {
        return 0L;
    }

    /// Integer instrument identifier.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Number of bid price levels in this snapshot (0..depth).
    ///
    /// @return the bid level count
    int bidLevelCount();

    /// Number of ask price levels in this snapshot (0..depth).
    ///
    /// @return the ask level count
    int askLevelCount();

    /// Bid price at the given level (0=best bid).
    ///
    /// @param level 0-based depth level
    ///
    /// @return price in fixed-point at `PriceScale.UNIT` (× 10⁹)
    long bidPrice(int level);

    /// Bid quantity at the given level.
    ///
    /// @param level 0-based depth level
    ///
    /// @return aggregate quantity at this price level
    long bidQuantity(int level);

    /// Ask price at the given level (0=best ask).
    ///
    /// @param level 0-based depth level
    ///
    /// @return price in fixed-point at `PriceScale.UNIT` (× 10⁹)
    long askPrice(int level);

    /// Ask quantity at the given level.
    ///
    /// @param level 0-based depth level
    ///
    /// @return aggregate quantity at this price level
    long askQuantity(int level);
}
