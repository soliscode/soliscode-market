/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;

/// A book-delta event sent from the matching layer to the market data layer.
///
/// Carries one or more per-level changes (ADD / MODIFY / DELETE) for one instrument
/// after a single book-changing operation. Per-level `UpdateAction` ordinals map to
/// FIX `MDUpdateAction` (tag 279) values. The sequence number is shared with the
/// per-instrument `BookChanged` counter — a subscriber applying a mixed stream of
/// `BookChanged` and `BookDelta` events sees a strictly monotonic, gap-free
/// sequence.
///
/// Implementations may be flyweights or POJOs. Per the Feature 026 design, bid
/// entries ordered best-first (descending price) are encoded with `side=0`; ask
/// entries best-first (ascending price) use `side=1`.
@NullMarked
public interface BookDelta {

    /// Per-instrument monotonic sequence number shared with `BookChanged` events.
    ///
    /// @return the per-instrument sequence number
    long sequenceNumber();

    /// Integer instrument identifier.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Number of per-level change entries in this delta (1..maxDeltaEntries).
    ///
    /// @return the entry count
    int entryCount();

    /// Side of the affected level.
    ///
    /// @param entry 0-based entry index
    /// @return 0 for Buy (bid), 1 for Sell (ask)
    int side(int entry);

    /// Price of the affected level in fixed-point at `PriceScale.UNIT` (× 10⁹).
    ///
    /// @param entry 0-based entry index
    /// @return price fixed-point at `PriceScale.UNIT` (× 10⁹)
    long price(int entry);

    /// Aggregate quantity at the affected level after the change.
    ///
    /// For `ADD` and `MODIFY` entries this is the new aggregate quantity. For
    /// `DELETE` entries this is always zero.
    ///
    /// @param entry 0-based entry index
    /// @return aggregate quantity at the level after the change
    long quantity(int entry);

    /// FIX `MDUpdateAction` wire value for this entry.
    ///
    /// @param entry 0-based entry index
    /// @return 0 for ADD, 1 for MODIFY, 2 for DELETE (matches `UpdateAction.fixWireValue()`)
    int updateAction(int entry);

    /// Number of resting orders at the level after the change.
    ///
    /// Only meaningful when the `ORDER_COUNT` field group is enabled. Implementations
    /// return `0` when the group is disabled.
    ///
    /// @param entry 0-based entry index
    /// @return order count after the change, or 0 when `ORDER_COUNT` is disabled
    int orderCount(int entry);
}
