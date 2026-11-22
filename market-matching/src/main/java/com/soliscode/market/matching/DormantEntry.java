/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Lightweight index record for a single dormant peg order. Instances are drawn
/// from `DormantEntryPool`.
///
/// Does not copy order fields -- all pricing/quantity data remains in
/// `OrderState`. This is an index record only.
///
/// Thread safety: NOT thread-safe. Single-threaded access on matching thread.
public final class DormantEntry {

    /// Reference price was unavailable when the order was last evaluated.
    public static final byte REFERENCE_UNAVAILABLE  = 0;
    /// Order would cross the book if activated at the computed price.
    public static final byte CROSSING_PREVENTION    = 1;
    /// Instrument is in a non-continuous trading phase.
    public static final byte NON_CONTINUOUS_PHASE   = 2;
    /// The book could not create a price level for the order's pegged price (T-0222): the
    /// instrument's price-level limit was reached. The order waits and is tried again on each
    /// reprice pass.
    public static final byte PRICE_LEVEL_LIMIT      = 3;

    long orderId;
    byte pegType;
    byte side;
    /// One of the dormancy reason constants.
    byte dormancyReason;
    int  subArraySlot;

    /// Creates an uninitialized dormant entry (call `reset()` before use).
    public DormantEntry() {}

    /// Returns the order ID.
    ///
    /// @return the order ID
    public long orderId()           { return orderId; }

    /// Returns the peg type (`PegType.wireValue`).
    ///
    /// @return the peg type wire value
    public byte pegType()           { return pegType; }

    /// Returns the side (`Side.wireValue`).
    ///
    /// @return the side wire value
    public byte side()              { return side; }

    /// Returns the dormancy reason code.
    ///
    /// @return the dormancy reason
    public byte dormancyReason()    { return dormancyReason; }

    /// Returns the sub-array slot for swap-remove.
    ///
    /// @return the slot index
    public int  subArraySlot()      { return subArraySlot; }

    /// Sets the order ID.
    ///
    /// @param v the order ID
    public void orderId(final long v)           { this.orderId = v; }

    /// Sets the peg type.
    ///
    /// @param v the peg type wire value
    public void pegType(final byte v)           { this.pegType = v; }

    /// Sets the side.
    ///
    /// @param v the side wire value
    public void side(final byte v)              { this.side = v; }

    /// Sets the dormancy reason.
    ///
    /// @param v the dormancy reason code
    public void dormancyReason(final byte v)    { this.dormancyReason = v; }

    /// Sets the sub-array slot.
    ///
    /// @param v the slot index
    public void subArraySlot(final int v)       { this.subArraySlot = v; }

    /// Resets all fields for pool reuse.
    public void reset() {
        orderId = 0;
        pegType = 0;
        side = 0;
        dormancyReason = 0;
        subArraySlot = -1;
    }
}
