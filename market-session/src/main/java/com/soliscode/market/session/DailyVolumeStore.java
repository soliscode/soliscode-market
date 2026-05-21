package com.soliscode.market.session;

import java.util.function.BiConsumer;

import org.agrona.collections.Long2ObjectHashMap;

/// Tracks daily cumulative filled quantity and notional per (accountId, instrumentId) pair.
/// Reset at market open via `.resetAll()`.
///
/// Thread safety: all reads and writes acquire `synchronized` on the per-record lock.
public final class DailyVolumeStore {

    private final Long2ObjectHashMap<DailyVolumeRecord> records = new Long2ObjectHashMap<>();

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
        if (record == null) {
            record = new DailyVolumeRecord();
            records.put(key, record);
        }
        return record;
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
        for (Long2ObjectHashMap<DailyVolumeRecord>.ValueIterator it = records.values().iterator();
                it.hasNext(); ) {
            it.next().reset();
        }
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
        for (Long2ObjectHashMap<DailyVolumeRecord>.EntryIterator it = records.entrySet().iterator();
                it.hasNext(); ) {
            Long2ObjectHashMap.EntryIterator entry = (Long2ObjectHashMap.EntryIterator) it;
            it.next();
            action.accept(entry.getLongKey(), records.get(entry.getLongKey()));
        }
    }

    /// Returns the number of tracked (accountId, instrumentId) pairs.
    ///
    /// @return the record count
    public int size() {
        return records.size();
    }
}
