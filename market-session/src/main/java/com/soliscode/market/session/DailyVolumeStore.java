/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.BiConsumer;
import java.util.function.IntPredicate;

import org.agrona.collections.Long2ObjectHashMap;

/// Tracks daily cumulative filled quantity and notional per (accountId, instrumentId) pair.
/// Reset at each shard's close of a day (T-0523): [#resetInstruments], or [#resetAll] off a cluster.
///
/// Thread safety: a record's reads and writes acquire `synchronized` on the record. The map is
/// copy-on-write (T-0307): no store-wide lock on a read.
public final class DailyVolumeStore {

    /// T-0307: copy-on-write. Readers (the pre-trade checks on the order path) read the published map
    /// without a lock; it is never changed once published. A writer that misses (a new account and
    /// instrument) copies it under the store's lock and publishes the copy. The outbound and the RFQ
    /// response pollers both write, so a plain map would not do.
    private volatile Long2ObjectHashMap<DailyVolumeRecord> records = new Long2ObjectHashMap<>();

    /// Creates an empty daily volume store.
    public DailyVolumeStore() {}

    /// Returns the current record, creating a zero-initialized entry on first call.
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @return the existing or newly created record
    public DailyVolumeRecord getOrCreate(final int accountId, final int instrumentId) {
        long key = PositionStore.compositeKey(accountId, instrumentId);
        DailyVolumeRecord record = records.get(key);
        if (record != null) {
            return record;
        }
        synchronized (this) {
            Long2ObjectHashMap<DailyVolumeRecord> current = records;
            record = current.get(key);
            if (record == null) {
                record = new DailyVolumeRecord();
                Long2ObjectHashMap<DailyVolumeRecord> copy = new Long2ObjectHashMap<>(current);
                copy.put(key, record);
                records = copy;
            }
            return record;
        }
    }

    /// Called on fill notification (session thread).
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @param fillQty the filled quantity
    /// @param fillNotional the filled notional value
    public void onFill(final int accountId, final int instrumentId, final long fillQty, final long fillNotional) {
        getOrCreate(accountId, instrumentId).addFill(fillQty, fillNotional);
    }

    /// Resets all records to zero atomically per-record (market open signal).
    public void resetAll() {
        records.forEachLong((key, record) -> record.reset());
    }

    /// T-0523 (ADR 061, section 4): resets the records of the instruments a shard's close ends, at that
    /// shard's `DAY_CLOSED`, as the aggregation replica resets the shard's rows.
    ///
    /// @param instruments whether an instrument is one of the shard's
    public void resetInstruments(final IntPredicate instruments) {
        records.forEachLong((key, record) -> {
            if (instruments.test(PositionStore.instrumentOf(key))) {
                record.reset();
            }
        });
    }

    /// Resets a single record to zero (admin reset command).
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    public void reset(final int accountId, final int instrumentId) {
        DailyVolumeRecord record = records.get(PositionStore.compositeKey(accountId, instrumentId));
        if (record != null) {
            record.reset();
        }
    }

    /// Checks whether the proposed order would breach daily volume limits.
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @param orderQty the proposed order quantity
    /// @param orderNotional the proposed order notional value
    /// @param maxDailyQty maximum daily quantity limit; -1 = no limit
    /// @param maxDailyNotional maximum daily notional limit; -1 = no limit
    /// @return `true` if within limits; `false` if breached
    public boolean checkLimits(final int accountId, final int instrumentId,
                               final long orderQty, final long orderNotional,
                               final long maxDailyQty, final long maxDailyNotional) {
        return getOrCreate(accountId, instrumentId).checkLimits(
                orderQty, orderNotional, maxDailyQty, maxDailyNotional);
    }

    /// Read-only iteration for metrics or persistence snapshots.
    ///
    /// @param action callback receiving (compositeKey, record) for each entry
    public void forEach(final BiConsumer<Long, DailyVolumeRecord> action) {
        // T-0307: the published map is never changed; no shared iterator (Agrona caches one per map).
        records.forEachLong(action::accept);
    }

    /// Returns the number of tracked (accountId, instrumentId) pairs.
    ///
    /// @return the record count
    public int size() {
        return records.size();
    }
}
