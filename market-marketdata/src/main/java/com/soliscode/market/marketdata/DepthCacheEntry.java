/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

import java.util.Arrays;
import java.util.Set;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.InstrumentReference;

/// Pre-allocated depth state for a single instrument.
///
/// Arrays are sized to `depth` at construction. All updates
/// are in-place overwrites — no allocation after startup.
///
/// Thread safety: written only by the single MD event pump thread
/// (relay-drain thread on B/C standby).
///
/// The `generation` field is incremented twice per mutator — odd value while
/// a write is in progress, even when quiescent — implementing the T-0104
/// seq-lock pattern that lets off-thread readers detect torn reads. Because
/// the writer is single-threaded by class invariant, a plain `volatile++` is
/// sufficient; the suppression below acknowledges that ErrorProne's generic
/// `NonAtomicVolatileUpdate` warning does not apply under this threading
/// contract.
@SuppressWarnings("NonAtomicVolatileUpdate")
public class DepthCacheEntry {

    private final int depth;
    private final String symbol;
    /// Feature 041 RD-5: the instrument's reference data, written into its FIX market data.
    private final InstrumentReference reference;

    // DEPTH (always present)
    private int bidCount;
    private int askCount;
    private final long[] bidPrices;
    private final long[] bidQtys;
    private final long[] askPrices;
    private final long[] askQtys;

    // ORDER_COUNT (optional)
    private final int @Nullable [] bidOrderCounts;  // null if ORDER_COUNT disabled
    private final int @Nullable [] askOrderCounts;  // null if ORDER_COUNT disabled

    // LAST_TRADE (optional)
    private long lastPx;
    private long lastQty;

    // TRADING_STATUS (optional)
    private int tradingStatus;

    // SESSION_STATS (optional)
    private long highPx;
    private long lowPx;
    private long openPx;
    private long closePx;
    private long totalVolume;

    /// Latest per-instrument sequence number observed (Feature 026, Rule IMD-06).
    /// Incremented by both `updateFromBookChanged(BookChanged)` and
    /// `applyDelta(BookDelta)`; read by `MarketDataFIXAcceptor` to stamp `RptSeq`
    /// on initial snapshots for incremental subscribers.
    private long lastSequenceNumber;

    /// Seq-lock generation counter (T-0104). Bracketed odd → even by each
    /// writer method to allow off-thread readers (`DepthCacheSnapshotProvider`)
    /// to detect torn reads. Odd value means "write in progress"; even means
    /// "quiescent". Readers retry until two volatile reads return the same
    /// even value bracketing their payload reads. Single writer
    /// (MD event pump thread) means a plain increment is sufficient.
    private volatile int generation;

    /// Creates a new depth cache entry for the given instrument.
    ///
    /// @param depthArg maximum number of price levels per side
    /// @param symbolArg the instrument symbol
    /// @param enabledGroups field groups to enable for this entry
    public DepthCacheEntry(final int depthArg, final String symbolArg, final Set<FieldGroup> enabledGroups) {
        this(depthArg, symbolArg, enabledGroups, InstrumentReference.NONE);
    }

    /// Creates a new depth cache entry for an instrument with reference data (Feature 041 RD-5).
    ///
    /// @param depthArg maximum number of price levels per side
    /// @param symbolArg the instrument symbol
    /// @param enabledGroups field groups to enable for this entry
    /// @param referenceArg the instrument's reference data, [InstrumentReference#NONE] for none
    public DepthCacheEntry(final int depthArg, final String symbolArg, final Set<FieldGroup> enabledGroups,
                           final InstrumentReference referenceArg) {
        this.depth = depthArg;
        this.symbol = symbolArg;
        this.reference = referenceArg;
        this.bidPrices = new long[depthArg];
        this.bidQtys = new long[depthArg];
        this.askPrices = new long[depthArg];
        this.askQtys = new long[depthArg];
        this.bidOrderCounts = enabledGroups.contains(FieldGroup.ORDER_COUNT) ? new int[depthArg] : null;
        this.askOrderCounts = enabledGroups.contains(FieldGroup.ORDER_COUNT) ? new int[depthArg] : null;
    }

    /// Overwrites depth arrays from a BookChanged event.
    /// O(depth) copy -- no allocation.
    ///
    /// @param event the book-changed event to apply
    public void updateFromBookChanged(final BookChanged event) {
        generation++;  // odd: write in progress (T-0104 seq-lock)
        try {
            // T-0259: the matching engine reports up to ten levels a side; this entry keeps its
            // published depth (market.market-data.depth, five by default) and the levels below it
            // are dropped, as `applyDelta` drops them. Copying them all threw on the sixth level.
            this.bidCount = Math.min(event.bidLevelCount(), depth);
            this.askCount = Math.min(event.askLevelCount(), depth);
            for (int i = 0; i < bidCount; i++) {
                bidPrices[i] = event.bidPrice(i);
                bidQtys[i] = event.bidQuantity(i);
            }
            for (int i = 0; i < askCount; i++) {
                askPrices[i] = event.askPrice(i);
                askQtys[i] = event.askQuantity(i);
            }
            long eventSeq = event.sequenceNumber();
            if (eventSeq > 0) {
                this.lastSequenceNumber = eventSeq;
            }
        } finally {
            // Even: write complete. T-0259: also when the update fails. Left odd, every reader of
            // this entry retried until it gave up, for good: no snapshot of the instrument could
            // be read again, and no subscriber of it was served its first one.
            generation++;
        }
    }

    /// Applies a per-level `BookDelta` event in place (Feature 026, Rule IMD-07).
    /// Entries are applied in the order they appear in the delta. ADD inserts
    /// a new level at the appropriate sorted position; MODIFY overwrites the
    /// quantity at a matching price; DELETE removes the level.
    ///
    /// Levels falling outside the published depth window are silently ignored,
    /// matching the snapshot truncation semantics of `updateFromBookChanged`.
    ///
    /// @param delta the per-level delta event to apply
    public void applyDelta(final BookDelta delta) {
        generation++;  // odd: write in progress (T-0104 seq-lock)
        try {
            int count = delta.entryCount();
            for (int i = 0; i < count; i++) {
                int side = delta.side(i);
                long price = delta.price(i);
                long qty = delta.quantity(i);
                int action = delta.updateAction(i);
                int ordCnt = delta.orderCount(i);
                switch (action) {
                    case 0 -> applyAdd(side, price, qty, ordCnt);
                    case 1 -> applyModify(side, price, qty, ordCnt);
                    case 2 -> applyDelete(side, price);
                    default -> { /* unknown action: ignore */ }
                }
            }
            this.lastSequenceNumber = delta.sequenceNumber();
        } finally {
            generation++;  // even: write complete, also when the update fails (T-0259)
        }
    }

    private void applyAdd(final int side, final long price, final long qty, final int ordCnt) {
        long[] prices = (side == 0) ? bidPrices : askPrices;
        long[] qtys   = (side == 0) ? bidQtys   : askQtys;
        int[]  ords   = (side == 0) ? bidOrderCounts : askOrderCounts;
        int    count  = (side == 0) ? bidCount  : askCount;

        int insertAt = insertionPoint(side == 0, prices, count, price);

        if (count < depth) {
            insertLevel(prices, qtys, ords, insertAt, count - insertAt, price, qty, ordCnt);
            if (side == 0) {
                bidCount++;
            } else {
                askCount++;
            }
        } else if (insertAt < depth) {
            // Displace the worst level off the bottom of the window.
            insertLevel(prices, qtys, ords, insertAt, depth - insertAt - 1, price, qty, ordCnt);
        }
        // else: insertAt == depth && count == depth → level is outside
        // published window; silently ignore, consistent with truncation.
    }

    /// Binary-searches a sorted side for the index a new level at `price` goes
    /// in: bids are held descending, asks ascending.
    private static int insertionPoint(final boolean bid, final long[] prices, final int count, final long price) {
        int lo = 0;
        int hi = count;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            boolean before = bid ? (prices[mid] < price) : (prices[mid] > price);
            if (before) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    /// Shifts `tail` levels starting at `insertAt` down one slot and writes the
    /// new level at `insertAt`.
    private static void insertLevel(final long[] prices, final long[] qtys, final int @Nullable [] ords,
            final int insertAt, final int tail, final long price, final long qty, final int ordCnt) {
        if (tail > 0) {
            System.arraycopy(prices, insertAt, prices, insertAt + 1, tail);
            System.arraycopy(qtys,   insertAt, qtys,   insertAt + 1, tail);
            if (ords != null) {
                System.arraycopy(ords, insertAt, ords, insertAt + 1, tail);
            }
        }
        prices[insertAt] = price;
        qtys[insertAt] = qty;
        if (ords != null) {
            ords[insertAt] = ordCnt;
        }
    }

    private void applyModify(final int side, final long price, final long qty, final int ordCnt) {
        long[] prices = (side == 0) ? bidPrices : askPrices;
        long[] qtys   = (side == 0) ? bidQtys   : askQtys;
        int[]  ords   = (side == 0) ? bidOrderCounts : askOrderCounts;
        int    count  = (side == 0) ? bidCount  : askCount;
        for (int i = 0; i < count; i++) {
            if (prices[i] == price) {
                qtys[i] = qty;
                if (ords != null) {
                    ords[i] = ordCnt;
                }
                return;
            }
        }
        // Price not found (below published depth): ignore.
    }

    private void applyDelete(final int side, final long price) {
        long[] prices = (side == 0) ? bidPrices : askPrices;
        long[] qtys   = (side == 0) ? bidQtys   : askQtys;
        int[]  ords   = (side == 0) ? bidOrderCounts : askOrderCounts;
        int    count  = (side == 0) ? bidCount  : askCount;
        for (int i = 0; i < count; i++) {
            if (prices[i] == price) {
                int tail = count - i - 1;
                if (tail > 0) {
                    System.arraycopy(prices, i + 1, prices, i, tail);
                    System.arraycopy(qtys,   i + 1, qtys,   i, tail);
                    if (ords != null) {
                        System.arraycopy(ords, i + 1, ords, i, tail);
                    }
                }
                if (side == 0) {
                    bidCount--;
                } else {
                    askCount--;
                }
                return;
            }
        }
    }

    /// Updates session statistics from a fill event.
    ///
    /// @param fillPrice the fill price (scaled long)
    /// @param fillQty the fill quantity
    public void updateFromFill(final long fillPrice, final long fillQty) {
        this.lastPx = fillPrice;
        this.lastQty = fillQty;
        if (fillPrice > highPx) {
            highPx = fillPrice;
        }
        if (lowPx == 0 || fillPrice < lowPx) {
            lowPx = fillPrice;
        }
        if (openPx == 0) {
            openPx = fillPrice;
        }
        totalVolume += fillQty;
    }

    /// Clears all depth state (bid/ask levels and session statistics).
    /// Used by test reset to restore the entry to its initial empty state.
    public void clear() {
        bidCount = 0;
        askCount = 0;
        Arrays.fill(bidPrices, 0L);
        Arrays.fill(bidQtys, 0L);
        Arrays.fill(askPrices, 0L);
        Arrays.fill(askQtys, 0L);
        if (bidOrderCounts != null) {
            Arrays.fill(bidOrderCounts, 0);
        }
        if (askOrderCounts != null) {
            Arrays.fill(askOrderCounts, 0);
        }
        lastPx = 0;
        lastQty = 0;
        tradingStatus = 0;
        highPx = 0;
        lowPx = 0;
        openPx = 0;
        closePx = 0;
        totalVolume = 0;
        lastSequenceNumber = 0;
    }

    /// Returns the most recent per-instrument market-data sequence number
    /// observed (Feature 026, Rule IMD-06). Used to stamp `RptSeq` on initial
    /// snapshots for incremental subscribers.
    ///
    /// @return the last observed sequence number (0 if no events have been applied)
    public long lastSequenceNumber() {
        return lastSequenceNumber;
    }

    /// Returns the current seq-lock generation (T-0104). Used by
    /// `DepthCacheSnapshotProvider` (and any future off-thread reader) to
    /// detect torn reads: read generation → read fields → re-read generation;
    /// retry if values differ or the generation is odd. A volatile read; never
    /// blocks the writer.
    ///
    /// @return the generation counter; even = quiescent, odd = write in progress
    public int generation() {
        return generation;
    }

    /// Resets session statistics at the start of a new trading session.
    public void resetSessionStats() {
        highPx = 0;
        lowPx = 0;
        openPx = 0;
        totalVolume = 0;
        // closePx carries over from previous session until explicitly set
    }

    // Accessors

    /// Returns the maximum depth (number of price levels per side).
    ///
    /// @return the configured depth
    public int depth() { return depth; }

    /// Returns the instrument symbol.
    ///
    /// @return the symbol string
    public String symbol() { return symbol; }

    /// Returns the instrument's reference data (Feature 041 RD-5).
    ///
    /// @return the reference data; [InstrumentReference#NONE] when there is none
    public InstrumentReference reference() { return reference; }

    /// Returns the current number of bid levels.
    ///
    /// @return bid level count
    public int bidCount() { return bidCount; }

    /// Returns the current number of ask levels.
    ///
    /// @return ask level count
    public int askCount() { return askCount; }

    /// Returns the bid price at the given level.
    ///
    /// @param level the depth level index
    /// @return the bid price (scaled long)
    public long bidPrice(final int level) { return bidPrices[level]; }

    /// Returns the bid quantity at the given level.
    ///
    /// @param level the depth level index
    /// @return the bid quantity
    public long bidQty(final int level) { return bidQtys[level]; }

    /// Returns the ask price at the given level.
    ///
    /// @param level the depth level index
    /// @return the ask price (scaled long)
    public long askPrice(final int level) { return askPrices[level]; }

    /// Returns the ask quantity at the given level.
    ///
    /// @param level the depth level index
    /// @return the ask quantity
    public long askQty(final int level) { return askQtys[level]; }

    /// Returns the bid order count at the given level.
    ///
    /// @param level the depth level index
    /// @return the order count, or 0 if order counts are disabled
    public int bidOrderCount(final int level) {
        return bidOrderCounts != null ? bidOrderCounts[level] : 0;
    }

    /// Returns the ask order count at the given level.
    ///
    /// @param level the depth level index
    /// @return the order count, or 0 if order counts are disabled
    public int askOrderCount(final int level) {
        return askOrderCounts != null ? askOrderCounts[level] : 0;
    }

    /// Returns whether order count tracking is enabled.
    ///
    /// @return true if order counts are available
    public boolean hasOrderCounts() { return bidOrderCounts != null; }

    /// Returns the last trade price.
    ///
    /// @return the last trade price (scaled long)
    public long lastPx() { return lastPx; }

    /// Returns the last trade quantity.
    ///
    /// @return the last trade quantity
    public long lastQty() { return lastQty; }

    /// Returns the current trading status code.
    ///
    /// @return the trading status
    public int tradingStatus() { return tradingStatus; }

    /// Sets the trading status code.
    ///
    /// @param tradingStatusArg the new trading status
    public void setTradingStatus(final int tradingStatusArg) {
        this.tradingStatus = tradingStatusArg;
    }

    /// Returns the session high price.
    ///
    /// @return the high price (scaled long)
    public long highPx() { return highPx; }

    /// Returns the session low price.
    ///
    /// @return the low price (scaled long)
    public long lowPx() { return lowPx; }

    /// Returns the session opening price.
    ///
    /// @return the opening price (scaled long)
    public long openPx() { return openPx; }

    /// Returns the session closing price.
    ///
    /// @return the closing price (scaled long)
    public long closePx() { return closePx; }

    /// Sets the closing price.
    ///
    /// @param closePxArg the closing price (scaled long)
    public void setClosePx(final long closePxArg) { this.closePx = closePxArg; }

    /// Returns the cumulative session volume.
    ///
    /// @return the total volume
    public long totalVolume() { return totalVolume; }
}
