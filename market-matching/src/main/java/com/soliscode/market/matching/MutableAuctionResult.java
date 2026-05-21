package com.soliscode.market.matching;

import com.soliscode.market.api.AuctionResult;

/// Mutable implementation of `AuctionResult` for matching-layer auction uncrossing.
///
/// Pre-allocated per instrument; reset before each uncross to keep the auction path
/// allocation-free.
final class MutableAuctionResult implements AuctionResult {

    private static final int MAX_FILLS = 512;

    private boolean hasCrossing;
    private long executionPrice;
    private long matchedQuantity;
    private int fillCount;

    private final long[] buyOrderIds  = new long[MAX_FILLS];
    private final long[] sellOrderIds = new long[MAX_FILLS];
    private final long[] fillQtys     = new long[MAX_FILLS];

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
        if (fillCount < MAX_FILLS) {
            buyOrderIds[fillCount]  = buyOrderId;
            sellOrderIds[fillCount] = sellOrderId;
            fillQtys[fillCount]     = qty;
            fillCount++;
        }
    }

    @Override public boolean hasCrossing()              { return hasCrossing; }
    @Override public long executionPrice()              { return executionPrice; }
    @Override public long matchedQuantity()             { return matchedQuantity; }
    @Override public int fillCount()                    { return fillCount; }
    @Override public long buyOrderId(final int index)         { return buyOrderIds[index]; }
    @Override public long sellOrderId(final int index)        { return sellOrderIds[index]; }
    @Override public long fillQuantity(final int index)       { return fillQtys[index]; }
}
