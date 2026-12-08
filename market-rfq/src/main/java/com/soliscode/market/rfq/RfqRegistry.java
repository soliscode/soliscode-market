/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.TreeMap;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

/// Maintains the mapping from `rfqId` to active `RfqProcessor`.
///
/// ADR 065 (T-0310, section 5): walks go in RFQ id order ([#forEach]), so that the events a walk writes
/// come in an order that depends on no capacity (a hash map's order did), and a replay writes them as the
/// run did.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the RFQ consumer thread.
public class RfqRegistry {

    private final TreeMap<Long, RfqProcessor> map = new TreeMap<>();

    /// Creates an empty registry.
    ///
    /// @param initialCapacity ignored: the registry grows as RFQs open (kept for its callers)
    public RfqRegistry(final int initialCapacity) {
        // ordered by RFQ id; no capacity to size
    }

    /// Registers a processor under its RFQ id.
    ///
    /// @param rfqId the RFQ
    /// @param processor its processor
    public void put(final long rfqId, final RfqProcessor processor) {
        map.put(rfqId, processor);
    }

    /// The processor of an RFQ.
    ///
    /// @param rfqId the RFQ
    /// @return its processor, or `null`
    public @Nullable RfqProcessor get(final long rfqId) {
        return map.get(rfqId);
    }

    /// Removes an RFQ's processor.
    ///
    /// @param rfqId the RFQ
    /// @return the processor removed, or `null`
    public @Nullable RfqProcessor remove(final long rfqId) {
        return map.remove(rfqId);
    }

    /// Calls `action` with every registered processor, in RFQ id order. The action must not register or
    /// remove a processor.
    ///
    /// @param action the action
    public void forEach(final Consumer<RfqProcessor> action) {
        map.values().forEach(action);
    }

    /// The number of registered processors.
    ///
    /// @return the count
    public int size() {
        return map.size();
    }
}
