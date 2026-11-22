/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import com.soliscode.market.api.PriceReference;

/// Mutable POJO implementation of `PriceReference`.
///
/// Supports `.reset()` for object reuse without allocation.
///
/// Thread safety: NOT thread-safe. Single-threaded use assumed.
public class MutablePriceReference implements PriceReference {

    private int eventType;
    private int instrumentId;
    private long bestBidPrice;
    private long bestAskPrice;

    /// Creates a new mutable price reference with all fields zeroed.
    public MutablePriceReference() {}

    // --- PriceReference interface accessors ---

    @Override public int eventType()       { return eventType; }
    @Override public int instrumentId()    { return instrumentId; }
    @Override public long bestBidPrice()   { return bestBidPrice; }
    @Override public long bestAskPrice()   { return bestAskPrice; }

    // --- Mutators ---

    /// Sets the event type.
    /// @param v the event type value
    /// @return this instance for chaining
    public MutablePriceReference eventType(final int v)       { this.eventType = v;       return this; }
    /// Sets the instrument ID.
    /// @param v the instrument ID
    /// @return this instance for chaining
    public MutablePriceReference instrumentId(final int v)    { this.instrumentId = v;    return this; }
    /// Sets the best bid price.
    /// @param v the best bid price in fixed-point representation
    /// @return this instance for chaining
    public MutablePriceReference bestBidPrice(final long v)   { this.bestBidPrice = v;    return this; }
    /// Sets the best ask price.
    /// @param v the best ask price in fixed-point representation
    /// @return this instance for chaining
    public MutablePriceReference bestAskPrice(final long v)   { this.bestAskPrice = v;    return this; }

    /// Resets all fields to zero.
    public void reset() {
        eventType = 0;
        instrumentId = 0;
        bestBidPrice = 0;
        bestAskPrice = 0;
    }
}
