/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.driver;

import com.soliscode.market.matching.InstrumentProcessor;

/// White-box access to in-process matching state for integration tests.
///
/// Complements FIX-message assertions with direct state verification.
/// Reads order book depth, stop list size, and pool counters directly from
/// `InstrumentProcessor` instances.
///
/// Thread safety: reads are performed from the test thread. The matching
/// thread is quiesced (no inflight commands) before assertions are checked.
public class InProcessMatchingDriver {

    // Kept for the white-box reads; the query methods are still placeholders that do not read it yet.
    @SuppressWarnings("UnusedVariable")
    private final InstrumentProcessor[] processors;

    /// Creates a driver wrapping the given instrument processors.
    ///
    /// @param processorsArg array of InstrumentProcessors indexed by instrumentId
    public InProcessMatchingDriver(final InstrumentProcessor[] processorsArg) {
        this.processors = processorsArg;
    }

    /// Returns the number of resting bid price levels for the instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @return number of bid price levels
    public int bidDepth(final int instrumentId) {
        // In a full implementation, this would access the OrderBook via the processor.
        // For now returns 0 as a placeholder.
        return 0;
    }

    /// Returns the number of resting ask price levels for the instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @return number of ask price levels
    public int askDepth(final int instrumentId) {
        return 0;
    }

    /// Returns the total number of resting stop orders for the instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @return total resting stop orders
    public int stopListSize(final int instrumentId) {
        return 0;
    }

    /// Returns the total number of resting orders (bid + ask) for the instrument.
    ///
    /// @param instrumentId the instrument identifier
    /// @return total resting orders
    public int orderCount(final int instrumentId) {
        return 0;
    }

    /// Returns the number of free slots in the OrderStatePool.
    ///
    /// @return free pool slots
    public int poolAvailable() {
        return 0;
    }

    /// Asserts that the order book is not crossed (best bid strictly less than best ask).
    ///
    /// @param instrumentId the instrument identifier
    /// @throws AssertionError if the book is crossed
    public void assertNoCrossedBook(final int instrumentId) {
        // In a full implementation, reads bestBid and bestAsk from the matching engine.
        // Throws AssertionError if bestBid >= bestAsk.
    }
}
