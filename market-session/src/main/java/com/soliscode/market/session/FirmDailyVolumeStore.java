/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.collections.Long2ObjectHashMap;

/// Aggregates daily cumulative fills per (firmId, instrumentId) pair.
///
/// Same structure as `DailyVolumeStore`, keyed on firmId instead of accountId.
///
/// Thread safety: all reads and writes acquire `synchronized` on the per-record lock.
public final class FirmDailyVolumeStore {

    private final Long2ObjectHashMap<DailyVolumeRecord> records = new Long2ObjectHashMap<>();

    /// Creates an empty firm daily volume store.
    public FirmDailyVolumeStore() {}

    /// Returns the current record, creating a zero-initialized entry on first call.
    ///
    /// @param firmId the firm identifier
    /// @param instrumentId the instrument identifier
    /// @return the existing or newly created record
    public DailyVolumeRecord getOrCreate(final int firmId, final int instrumentId) {
        long key = PositionStore.compositeKey(firmId, instrumentId);
        DailyVolumeRecord record = records.get(key);
        if (record == null) {
            record = new DailyVolumeRecord();
            records.put(key, record);
        }
        return record;
    }

    /// Called on fill notification. Updates the firm-level daily volume.
    ///
    /// @param firmId the firm identifier
    /// @param instrumentId the instrument identifier
    /// @param fillQty the filled quantity
    /// @param fillNotional the filled notional value
    public void onFill(final int firmId, final int instrumentId, final long fillQty, final long fillNotional) {
        getOrCreate(firmId, instrumentId).addFill(fillQty, fillNotional);
    }

    /// Resets all records to zero (market open signal).
    public void resetAll() {
        for (Long2ObjectHashMap<DailyVolumeRecord>.ValueIterator it = records.values().iterator();
                it.hasNext(); ) {
            it.next().reset();
        }
    }

    /// Resets a single record to zero (admin reset command).
    ///
    /// @param firmId the firm identifier
    /// @param instrumentId the instrument identifier
    public void reset(final int firmId, final int instrumentId) {
        DailyVolumeRecord record = records.get(PositionStore.compositeKey(firmId, instrumentId));
        if (record != null) {
            record.reset();
        }
    }

    /// Returns the number of tracked (firmId, instrumentId) pairs.
    ///
    /// @return the record count
    public int size() {
        return records.size();
    }
}
