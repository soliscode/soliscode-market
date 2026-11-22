/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.collections.Long2ObjectHashMap;

/// Aggregates cumulative filled quantity per (firmId, instrumentId) pair, summing fills from
/// all participants in the firm.
///
/// Same structure and lock discipline as `PositionStore`, keyed on firmId instead of
/// accountId.
///
/// Thread safety: all reads and writes acquire `synchronized` on the per-record lock.
public final class FirmPositionStore {

    private final Long2ObjectHashMap<PositionRecord> records = new Long2ObjectHashMap<>();

    /// Creates an empty firm position store.
    public FirmPositionStore() {}

    /// Returns the current record, creating a zero-initialized entry on first call.
    ///
    /// @param firmId the firm identifier
    /// @param instrumentId the instrument identifier
    /// @return the existing or newly created position record
    public PositionRecord getOrCreate(final int firmId, final int instrumentId) {
        long key = PositionStore.compositeKey(firmId, instrumentId);
        PositionRecord record = records.get(key);
        if (record == null) {
            record = new PositionRecord();
            records.put(key, record);
        }
        return record;
    }

    /// Called on fill notification. Updates the firm-level position.
    ///
    /// @param firmId the firm identifier
    /// @param instrumentId the instrument identifier
    /// @param side the trade side (0=Buy, 1=Sell)
    /// @param fillQty the filled quantity
    public void onFill(final int firmId, final int instrumentId, final int side, final long fillQty) {
        getOrCreate(firmId, instrumentId).addFill(side, fillQty);
    }

    /// Resets a single record to the specified values (admin reset command).
    ///
    /// @param firmId the firm identifier
    /// @param instrumentId the instrument identifier
    /// @param longQty the long position quantity to set
    /// @param shortQty the short position quantity to set
    public void reset(final int firmId, final int instrumentId, final long longQty, final long shortQty) {
        getOrCreate(firmId, instrumentId).reset(longQty, shortQty);
    }

    /// Returns the number of tracked (firmId, instrumentId) pairs.
    ///
    /// @return the record count
    public int size() {
        return records.size();
    }
}
