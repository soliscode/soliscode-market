package com.soliscode.market.session;

import java.util.function.BiConsumer;

import org.agrona.collections.Long2ObjectHashMap;

/// Tracks cumulative filled quantity per (accountId, instrumentId) pair across all trading sessions.
/// Not reset at end of day.
///
/// Thread safety: all reads (pre-trade check) and writes (fill notification, admin reset) acquire
/// `synchronized` on the per-record lock. Records are never removed.
public final class PositionStore {

    private final Long2ObjectHashMap<PositionRecord> records = new Long2ObjectHashMap<>();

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
        if (record == null) {
            record = new PositionRecord();
            records.put(key, record);
        }
        return record;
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
    public void resetAll() {
        records.clear();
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

    /// Read-only iteration for metrics or persistence snapshots.
    ///
    /// @param action callback receiving composite key and record
    public void forEach(final BiConsumer<Long, PositionRecord> action) {
        for (Long2ObjectHashMap<PositionRecord>.EntryIterator it = records.entrySet().iterator();
                it.hasNext(); ) {
            Long2ObjectHashMap.EntryIterator entry = (Long2ObjectHashMap.EntryIterator) it;
            it.next();
            action.accept(entry.getLongKey(), records.get(entry.getLongKey()));
        }
    }

    /// Returns the number of tracked position records.
    /// @return the store size
    public int size() {
        return records.size();
    }

    static long compositeKey(final int highBits, final int lowBits) {
        return ((long) highBits << 32) | (lowBits & 0xFFFFFFFFL);
    }
}
