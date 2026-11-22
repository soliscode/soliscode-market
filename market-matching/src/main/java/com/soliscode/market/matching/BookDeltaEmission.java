/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.Transport;

/// Bundle of dependencies that enable `BookDelta` emission from
/// `InstrumentProcessor`. Passed as a single constructor argument so callers
/// that do not use the incremental feed can pass `null` to opt out.
///
/// Used by Feature 026 to decide between emitting a `BookDelta` (per-level
/// change) or falling back to a `BookChanged` (full snapshot) when more than
/// `maxDeltaEntries` levels changed in one operation.
public final class BookDeltaEmission {

    private final BookDeltaBufferPool pool;
    private final Transport<?, BookDelta> transport;
    private final int maxDeltaEntries;
    private final boolean orderCountEnabled;

    /// Creates a delta emission configuration.
    ///
    /// @param poolArg pool of pre-allocated `MutableBookDelta` instances
    /// @param transportArg transport for delta events to the market-data consumer
    /// @param maxDeltaEntriesArg maximum per-level entries per delta; above this the
    ///     matching layer falls back to a `BookChanged` full snapshot
    /// @param orderCountEnabledArg true when the `ORDER_COUNT` field group is enabled
    public BookDeltaEmission(final BookDeltaBufferPool poolArg,
                             final Transport<?, BookDelta> transportArg,
                             final int maxDeltaEntriesArg,
                             final boolean orderCountEnabledArg) {
        if (poolArg == null) {
            throw new IllegalArgumentException("pool must not be null");
        }
        if (transportArg == null) {
            throw new IllegalArgumentException("transport must not be null");
        }
        if (maxDeltaEntriesArg <= 0) {
            throw new IllegalArgumentException(
                    "maxDeltaEntries must be positive: " + maxDeltaEntriesArg);
        }
        this.pool = poolArg;
        this.transport = transportArg;
        this.maxDeltaEntries = maxDeltaEntriesArg;
        this.orderCountEnabled = orderCountEnabledArg;
    }

    /// Returns the delta buffer pool.
    ///
    /// @return the delta buffer pool
    public BookDeltaBufferPool pool() { return pool; }

    /// Returns the transport carrying delta events.
    ///
    /// @return the transport carrying delta events
    public Transport<?, BookDelta> transport() { return transport; }

    /// Returns the configured maximum number of per-level entries per delta.
    ///
    /// @return the configured maximum number of per-level entries per delta
    public int maxDeltaEntries() { return maxDeltaEntries; }

    /// Returns whether ORDER_COUNT is encoded per entry.
    ///
    /// @return whether ORDER_COUNT is encoded per entry
    public boolean orderCountEnabled() { return orderCountEnabled; }
}
