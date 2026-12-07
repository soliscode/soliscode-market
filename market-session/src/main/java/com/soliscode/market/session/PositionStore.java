/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.function.BiConsumer;

import org.agrona.collections.Long2ObjectHashMap;

/// Tracks cumulative filled quantity per (accountId, instrumentId) pair across all trading sessions.
/// Not reset at end of day.
///
/// Thread safety: a record's reads (pre-trade check) and writes (fill notification, admin reset) acquire
/// `synchronized` on the record. The map is copy-on-write (T-0307): no store-wide lock on a read.
public final class PositionStore {

    /// T-0307: copy-on-write. Readers (the pre-trade checks on the order path) read the published map
    /// without a lock; it is never changed once published. A writer that misses (a new account and
    /// instrument) copies it under the store's lock and publishes the copy. The outbound and the RFQ
    /// response pollers both write, so a plain map would not do.
    private volatile Long2ObjectHashMap<PositionRecord> records = new Long2ObjectHashMap<>();

    /// Creates an empty position store.
    public PositionStore() {}

    /// Returns the current record, creating a zero-initialized
    /// entry on first call.
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @return the position record
    public PositionRecord getOrCreate(final int accountId, final int instrumentId) {
        long key = compositeKey(accountId, instrumentId);
        PositionRecord record = records.get(key);
        if (record != null) {
            return record;
        }
        synchronized (this) {
            Long2ObjectHashMap<PositionRecord> current = records;
            record = current.get(key);
            if (record == null) {
                record = new PositionRecord();
                Long2ObjectHashMap<PositionRecord> copy = new Long2ObjectHashMap<>(current);
                copy.put(key, record);
                records = copy;
            }
            return record;
        }
    }

    /// Called on fill notification (session thread). Updates the position for the given account
    /// and instrument.
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @param side 0=Buy, 1=Sell
    /// @param fillQty the quantity filled
    public void onFill(final int accountId, final int instrumentId, final int side, final long fillQty) {
        getOrCreate(accountId, instrumentId).addFill(side, fillQty);
    }

    /// Resets a single record to the specified values (admin reset).
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @param longQty the new long quantity
    /// @param shortQty the new short quantity
    public void reset(final int accountId, final int instrumentId, final long longQty, final long shortQty) {
        getOrCreate(accountId, instrumentId).reset(longQty, shortQty);
    }

    /// Clears all position records. Test-only — must be gated by config.
    public synchronized void resetAll() {
        records = new Long2ObjectHashMap<>();
    }

    /// Checks whether the proposed order would breach position
    /// limits.
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @param side 0=Buy, 1=Sell
    /// @param orderQty quantity of the proposed order
    /// @param maxNetLong maximum net long; -1 = no limit
    /// @param maxNetShort maximum net short; -1 = no limit
    /// @param maxGross maximum gross; -1 = no limit
    /// @return `true` if within limits; `false` if breached
    public boolean checkLimits(final int accountId, final int instrumentId, final int side, final long orderQty,
                               final long maxNetLong, final long maxNetShort, final long maxGross) {
        return getOrCreate(accountId, instrumentId).checkLimits(
                side, orderQty, maxNetLong, maxNetShort, maxGross);
    }

    /// T-0308: as [#checkLimits(int, int, int, long, long, long, long)], with quantities not yet counted
    /// here added first (RFQ trades in flight).
    ///
    /// @param accountId the account identifier
    /// @param instrumentId the instrument identifier
    /// @param side 0=Buy, 1=Sell
    /// @param orderQty the quantity proposed
    /// @param extraLong a quantity bought not yet counted
    /// @param extraShort a quantity sold not yet counted
    /// @param maxNetLong maximum net long; 0 or less for none
    /// @param maxNetShort maximum net short; 0 or less for none
    /// @param maxGross maximum gross; 0 or less for none
    /// @return `true` if within limits
    public boolean checkLimits(final int accountId, final int instrumentId, final int side, final long orderQty,
                               final long extraLong, final long extraShort, final long maxNetLong,
                               final long maxNetShort, final long maxGross) {
        return getOrCreate(accountId, instrumentId).checkLimits(
                side, orderQty, extraLong, extraShort, maxNetLong, maxNetShort, maxGross);
    }

    /// Read-only iteration for metrics or persistence snapshots.
    ///
    /// @param action callback receiving composite key and record
    public void forEach(final BiConsumer<Long, PositionRecord> action) {
        // T-0307: the published map is never changed; no shared iterator (Agrona caches one per map).
        records.forEachLong(action::accept);
    }

    /// Returns the number of tracked position records.
    /// @return the store size
    public int size() {
        return records.size();
    }

    static long compositeKey(final int highBits, final int lowBits) {
        return ((long) highBits << 32) | (lowBits & 0xFFFFFFFFL);
    }

    /// T-0523: the instrument (the low half) of a key made by [#compositeKey] from an account and an
    /// instrument.
    ///
    /// @param key the key
    /// @return the instrument
    static int instrumentOf(final long key) {
        return (int) key;
    }
}
