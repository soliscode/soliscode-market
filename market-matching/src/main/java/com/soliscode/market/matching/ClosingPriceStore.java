package com.soliscode.market.matching;

import java.util.Arrays;

/// Records and retrieves the official closing price per instrument.
///
/// Backed by a pre-allocated `long[]` indexed by `instrumentId`.
/// Reset at day start.
///
/// Thread safety: NOT thread-safe. Single-threaded access from matching threads only.
public final class ClosingPriceStore {

    private final long[] prices;

    /// Creates a store for closing prices.
    ///
    /// @param maxInstrumentId the maximum instrumentId (exclusive)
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
        prices[instrumentId] = price;
    }

    /// Returns the official closing price for the given instrument, or 0 if not set.
    ///
    /// @param instrumentId the instrument ID
    ///
    /// @return the closing price, or 0
    public long get(final int instrumentId) {
        return prices[instrumentId];
    }

    /// Resets all closing prices to 0. Called at day start.
    public void resetAll() {
        Arrays.fill(prices, 0L);
    }
}
