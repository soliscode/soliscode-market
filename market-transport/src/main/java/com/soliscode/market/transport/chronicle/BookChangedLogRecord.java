/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.util.Arrays;

/// Reusable flyweight holding one decoded book-changed log entry (see
/// [BookChangedLogCodec]): an instrument id and its full bid/ask depth.
///
/// Level arrays grow on demand and are then reused, so steady-state decoding
/// does not allocate.
///
/// Thread safety: NOT thread-safe; owned by one reader thread.
public final class BookChangedLogRecord {

    private static final int INITIAL_LEVELS = 16;

    private int instrumentId;
    private int bidLevelCount;
    private int askLevelCount;
    private long[] bidPrices = new long[INITIAL_LEVELS];
    private long[] bidQuantities = new long[INITIAL_LEVELS];
    private long[] askPrices = new long[INITIAL_LEVELS];
    private long[] askQuantities = new long[INITIAL_LEVELS];

    /// Creates an empty record; populate it with [BookChangedLogCodec#decode].
    public BookChangedLogRecord() {
    }

    /// Returns the instrument id.
    ///
    /// @return the instrument id
    public int instrumentId() {
        return instrumentId;
    }

    /// Returns the number of bid levels, best first.
    ///
    /// @return the number of bid levels, best first
    public int bidLevelCount() {
        return bidLevelCount;
    }

    /// Returns the number of ask levels, best first.
    ///
    /// @return the number of ask levels, best first
    public int askLevelCount() {
        return askLevelCount;
    }

    /// Returns the bid price at `level`.
    ///
    /// @param level zero-based bid level (0 = best)
    /// @return the bid price at `level`
    public long bidPrice(final int level) {
        return bidPrices[checkLevel(level, bidLevelCount)];
    }

    /// Returns the bid quantity at `level`.
    ///
    /// @param level zero-based bid level (0 = best)
    /// @return the bid quantity at `level`
    public long bidQuantity(final int level) {
        return bidQuantities[checkLevel(level, bidLevelCount)];
    }

    /// Returns the ask price at `level`.
    ///
    /// @param level zero-based ask level (0 = best)
    /// @return the ask price at `level`
    public long askPrice(final int level) {
        return askPrices[checkLevel(level, askLevelCount)];
    }

    /// Returns the ask quantity at `level`.
    ///
    /// @param level zero-based ask level (0 = best)
    /// @return the ask quantity at `level`
    public long askQuantity(final int level) {
        return askQuantities[checkLevel(level, askLevelCount)];
    }

    /// Sets the instrument and how many levels each side has; the levels are set next ([#bid], [#ask]). T-0524:
    /// public, so that a book made from a matching cluster's market data fills one.
    ///
    /// @param instrumentIdArg the instrument
    /// @param bidCount the bid levels
    /// @param askCount the ask levels
    public void reset(final int instrumentIdArg, final int bidCount, final int askCount) {
        this.instrumentId = instrumentIdArg;
        this.bidLevelCount = bidCount;
        this.askLevelCount = askCount;
        if (bidCount > bidPrices.length) {
            bidPrices = Arrays.copyOf(bidPrices, bidCount);
            bidQuantities = Arrays.copyOf(bidQuantities, bidCount);
        }
        if (askCount > askPrices.length) {
            askPrices = Arrays.copyOf(askPrices, askCount);
            askQuantities = Arrays.copyOf(askQuantities, askCount);
        }
    }

    /// Sets a bid level.
    ///
    /// @param level zero-based level (0 = best), below the count [#reset] set
    /// @param price its price
    /// @param quantity its quantity
    public void bid(final int level, final long price, final long quantity) {
        bidPrices[level] = price;
        bidQuantities[level] = quantity;
    }

    /// Sets an ask level.
    ///
    /// @param level zero-based level (0 = best), below the count [#reset] set
    /// @param price its price
    /// @param quantity its quantity
    public void ask(final int level, final long price, final long quantity) {
        askPrices[level] = price;
        askQuantities[level] = quantity;
    }

    private static int checkLevel(final int level, final int count) {
        if (level < 0 || level >= count) {
            throw new IndexOutOfBoundsException("level " + level + " outside [0, " + count + ")");
        }
        return level;
    }
}
