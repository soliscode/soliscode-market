/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import com.soliscode.market.api.BookChanged;

/// Mutable POJO implementation of `BookChanged`.
///
/// Pre-allocates bid/ask price and quantity arrays at construction time based on
/// configured depth. Supports `.reset()` for reuse without allocation.
///
/// Thread safety: NOT thread-safe. Single-threaded use assumed.
public class MutableBookChanged implements BookChanged {

    private int instrumentId;
    private long sequenceNumber;
    private int bidLevelCount;
    private int askLevelCount;
    private final long[] bidPrices;
    private final long[] bidQuantities;
    private final long[] askPrices;
    private final long[] askQuantities;

    /// Creates a new mutable book-changed with pre-allocated arrays.
    ///
    /// @param maxDepth the maximum number of price levels per side
    public MutableBookChanged(final int maxDepth) {
        if (maxDepth <= 0) {
            throw new IllegalArgumentException("maxDepth must be positive: " + maxDepth);
        }
        this.bidPrices = new long[maxDepth];
        this.bidQuantities = new long[maxDepth];
        this.askPrices = new long[maxDepth];
        this.askQuantities = new long[maxDepth];
    }

    // --- BookChanged interface accessors ---

    @Override public long sequenceNumber()      { return sequenceNumber; }
    @Override public int instrumentId()         { return instrumentId; }
    @Override public int bidLevelCount()        { return bidLevelCount; }
    @Override public int askLevelCount()        { return askLevelCount; }
    @Override public long bidPrice(final int level)   { return bidPrices[level]; }
    @Override public long bidQuantity(final int level){ return bidQuantities[level]; }
    @Override public long askPrice(final int level)   { return askPrices[level]; }
    @Override public long askQuantity(final int level){ return askQuantities[level]; }

    // --- Mutators ---

    /// Sets the instrument ID.
    /// @param id the instrument ID
    public void instrumentId(final int id)       { this.instrumentId = id; }

    /// Sets the per-instrument sequence number.
    /// @param seq the sequence number (shared with `BookDelta` for the same instrument)
    public void sequenceNumber(final long seq)   { this.sequenceNumber = seq; }
    /// Sets the bid level count.
    /// @param count the number of bid levels
    public void bidLevelCount(final int count)   { this.bidLevelCount = count; }
    /// Sets the ask level count.
    /// @param count the number of ask levels
    public void askLevelCount(final int count)   { this.askLevelCount = count; }

    /// Sets bid price and quantity at the given level.
    ///
    /// @param level the level index
    /// @param price the bid price
    /// @param quantity the bid quantity
    public void setBidLevel(final int level, final long price, final long quantity) {
        bidPrices[level] = price;
        bidQuantities[level] = quantity;
    }

    /// Sets ask price and quantity at the given level.
    ///
    /// @param level the level index
    /// @param price the ask price
    /// @param quantity the ask quantity
    public void setAskLevel(final int level, final long price, final long quantity) {
        askPrices[level] = price;
        askQuantities[level] = quantity;
    }

    /// Resets level counts to 0. Does not zero out backing arrays (they will be overwritten).
    public void reset() {
        bidLevelCount = 0;
        askLevelCount = 0;
    }

    /// Returns the maximum depth (number of price levels per side).
    ///
    /// @return the max depth
    public int maxDepth() {
        return bidPrices.length;
    }
}
