/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;

/// Records and retrieves the official closing price per instrument.
///
/// Backed by a `long[]` indexed by `instrumentId`, pre-allocated and grown for a larger id.
/// Reset at day start.
///
/// Thread safety: NOT thread-safe. Single-threaded access from matching threads only.
public final class ClosingPriceStore {

    private long[] prices;

    /// Creates a store for closing prices.
    ///
    /// @param maxInstrumentId the initial size; an instrument id at or past it grows the store (T-0258)
    public ClosingPriceStore(final int maxInstrumentId) {
        if (maxInstrumentId <= 0) {
            throw new IllegalArgumentException("maxInstrumentId must be positive");
        }
        this.prices = new long[maxInstrumentId];
    }

    /// Records the official closing price for the given instrument.
    ///
    /// @param instrumentId the instrument ID
    /// @param price the closing price; fixed-point x 10,000
    public void set(final int instrumentId, final long price) {
        // T-0258: an instrument id past the store's size grows it (an id of 1,024 or more threw at
        // the instrument's closing auction, and at the restore of a snapshot holding it). Rare: once
        // per new highest id, on the matching thread.
        if (instrumentId >= prices.length) {
            prices = Arrays.copyOf(prices, Math.max(instrumentId + 1, prices.length * 2));
        }
        prices[instrumentId] = price;
    }

    /// Returns the official closing price for the given instrument, or 0 if not set.
    ///
    /// @param instrumentId the instrument ID
    ///
    /// @return the closing price, or 0
    public long get(final int instrumentId) {
        return instrumentId < prices.length ? prices[instrumentId] : 0L;
    }

    /// Resets all closing prices to 0. Called at day start.
    public void resetAll() {
        Arrays.fill(prices, 0L);
    }
}
