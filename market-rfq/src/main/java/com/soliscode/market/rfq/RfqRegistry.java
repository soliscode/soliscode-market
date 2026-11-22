/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.function.Consumer;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;

/// Maintains the mapping from `rfqId` to active `RfqProcessor`.
///
/// Uses Agrona `Long2ObjectHashMap` for allocation-free long key lookup.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the RFQ consumer thread.
public class RfqRegistry {

    private final Long2ObjectHashMap<RfqProcessor> map;

    /// Creates a registry with the given initial capacity.
    ///
    /// @param initialCapacity initial hash map capacity
    public RfqRegistry(final int initialCapacity) {
        this.map = new Long2ObjectHashMap<>(initialCapacity, 0.65f);
    }

    /// Registers a processor for the given RFQ ID.
    ///
    /// @param rfqId the RFQ identifier
    /// @param processor the processor handling this RFQ
    public void put(final long rfqId, final RfqProcessor processor) {
        map.put(rfqId, processor);
    }

    /// Returns the processor for the given RFQ ID, or `null` if not found.
    ///
    /// @param rfqId the RFQ identifier
    /// @return the processor, or `null`
    public @Nullable RfqProcessor get(final long rfqId) {
        return map.get(rfqId);
    }

    /// Removes and returns the processor for the given RFQ ID.
    ///
    /// @param rfqId the RFQ identifier
    /// @return the removed processor, or `null`
    public RfqProcessor remove(final long rfqId) {
        return map.remove(rfqId);
    }

    /// T-0301: calls `action` for every RFQ held.
    ///
    /// @param action the action
    public void forEach(final Consumer<RfqProcessor> action) {
        map.values().forEach(action);
    }

    /// Returns the number of active RFQ entries.
    ///
    /// @return entry count
    public int size() {
        return map.size();
    }
}
