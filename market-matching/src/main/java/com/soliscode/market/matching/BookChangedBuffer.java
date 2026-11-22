/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.BookChanged;

/// Pre-allocated `BookChanged` implementation backed by an Agrona `UnsafeBuffer`.
///
/// The matching thread populates this buffer via `.populate` and enqueues it to
/// the market-data consumer. The consumer returns it to the pool after reading.
/// This round-trip keeps the hot path allocation-free.
///
/// Does not extend `UnsafeBuffer` — it wraps one as a field.
///
/// Thread safety: NOT thread-safe. Written by matching thread; read by market-data thread
/// after queue handoff.
public final class BookChangedBuffer implements BookChanged {

    // Layout: instrumentId(4) + bidCount(4) + askCount(4) + pad(4) + levels*(price8+qty8)
    private static final int HEADER_BYTES = 16;
    // price(8) + qty(8)
    private static final int LEVEL_BYTES  = 16;

    private final UnsafeBuffer buffer;
    private final int maxDepth;
    private int instrumentId;
    private long sequenceNumber;
    private int bidLevelCount;
    private int askLevelCount;

    // Pre-allocated arrays for bid/ask price and quantity (written by populate(), read by accessors)
    private final long[] bidPrices;
    private final long[] bidQuantities;
    private final long[] askPrices;
    private final long[] askQuantities;

    /// Creates a buffer for market data depth snapshots.
    ///
    /// @param maxDepthArg maximum number of price levels per side
    public BookChangedBuffer(final int maxDepthArg) {
        this.maxDepth = maxDepthArg;
        int capacity = HEADER_BYTES + maxDepthArg * 2 * LEVEL_BYTES;
        this.buffer = new UnsafeBuffer(new byte[capacity]);
        this.bidPrices = new long[maxDepthArg];
        this.bidQuantities = new long[maxDepthArg];
        this.askPrices = new long[maxDepthArg];
        this.askQuantities = new long[maxDepthArg];
    }

    /// Populates this buffer from the current order book depth snapshot.
    ///
    /// @param instrumentIdArg the instrument ID
    /// @param bidPricesIn bid prices in best-first (descending) order
    /// @param bidQtysIn bid quantities
    /// @param bidCount number of valid bid levels
    /// @param askPricesIn ask prices in best-first (ascending) order
    /// @param askQtysIn ask quantities
    /// @param askCount number of valid ask levels
    public void populate(final int instrumentIdArg,
                         final long[] bidPricesIn, final long[] bidQtysIn, final int bidCount,
                         final long[] askPricesIn, final long[] askQtysIn, final int askCount) {
        this.instrumentId = instrumentIdArg;
        this.bidLevelCount = Math.min(bidCount, maxDepth);
        this.askLevelCount = Math.min(askCount, maxDepth);

        System.arraycopy(bidPricesIn, 0, bidPrices, 0, bidLevelCount);
        System.arraycopy(bidQtysIn,   0, bidQuantities, 0, bidLevelCount);
        System.arraycopy(askPricesIn, 0, askPrices, 0, askLevelCount);
        System.arraycopy(askQtysIn,   0, askQuantities, 0, askLevelCount);
    }

    /// Sets the per-instrument sequence number for this event.
    ///
    /// @param seq the sequence number (shared with `BookDelta` events for the same instrument)
    public void sequenceNumber(final long seq) {
        this.sequenceNumber = seq;
    }

    @Override public long sequenceNumber()        { return sequenceNumber; }
    @Override public int instrumentId()           { return instrumentId; }
    @Override public int bidLevelCount()          { return bidLevelCount; }
    @Override public int askLevelCount()          { return askLevelCount; }
    @Override public long bidPrice(final int level)     { return bidPrices[level]; }
    @Override public long bidQuantity(final int level)  { return bidQuantities[level]; }
    @Override public long askPrice(final int level)     { return askPrices[level]; }
    @Override public long askQuantity(final int level)  { return askQuantities[level]; }

    /// Returns the underlying Agrona buffer for SBE encoders.
    ///
    /// @return the backing `UnsafeBuffer`
    public UnsafeBuffer buffer() { return buffer; }
}
