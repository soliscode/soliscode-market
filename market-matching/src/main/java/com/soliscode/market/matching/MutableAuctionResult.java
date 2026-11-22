/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;

import com.soliscode.market.api.AuctionResult;

/// Mutable implementation of `AuctionResult` for matching-layer auction uncrossing.
///
/// Pre-allocated per instrument; reset before each uncross to keep the auction path
/// allocation-free.
final class MutableAuctionResult implements AuctionResult {

    /// Fill pairs the result holds before it first grows; it grows as needed and never drops a
    /// pair (T-0234: pairs beyond a fixed 512 used to be discarded silently).
    private static final int INITIAL_FILLS = 512;

    private boolean hasCrossing;
    private long executionPrice;
    private long matchedQuantity;
    private int fillCount;

    private long[] buyOrderIds  = new long[INITIAL_FILLS];
    private long[] sellOrderIds = new long[INITIAL_FILLS];
    private long[] fillQtys     = new long[INITIAL_FILLS];

    void reset() {
        hasCrossing = false;
        executionPrice = 0;
        matchedQuantity = 0;
        fillCount = 0;
    }

    void setExecution(final long price, final long qty) {
        this.executionPrice = price;
        this.matchedQuantity = qty;
        this.hasCrossing = true;
    }

    void addFill(final long buyOrderId, final long sellOrderId, final long qty) {
        if (fillCount == fillQtys.length) {
            int grown = fillCount * 2;
            buyOrderIds = Arrays.copyOf(buyOrderIds, grown);
            sellOrderIds = Arrays.copyOf(sellOrderIds, grown);
            fillQtys = Arrays.copyOf(fillQtys, grown);
        }
        buyOrderIds[fillCount]  = buyOrderId;
        sellOrderIds[fillCount] = sellOrderId;
        fillQtys[fillCount]     = qty;
        fillCount++;
    }

    @Override public boolean hasCrossing()              { return hasCrossing; }
    @Override public long executionPrice()              { return executionPrice; }
    @Override public long matchedQuantity()             { return matchedQuantity; }
    @Override public int fillCount()                    { return fillCount; }
    @Override public long buyOrderId(final int index)         { return buyOrderIds[index]; }
    @Override public long sellOrderId(final int index)        { return sellOrderIds[index]; }
    @Override public long fillQuantity(final int index)       { return fillQtys[index]; }
}
