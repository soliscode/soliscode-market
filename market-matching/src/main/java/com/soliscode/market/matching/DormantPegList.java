/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;

/// Tracks dormant peg orders waiting for price updates or phase changes.
/// Owned by `InstrumentProcessor`. Mirrors the `StopList` pattern.
///
/// Orders are grouped into sub-arrays by peg type (and side for MARKET_PEG).
/// Each sub-array is a compact `long[]` of orderIds for fast iteration.
/// A `Long2ObjectHashMap` index provides O(1) cancel lookup.
///
/// Thread safety: NOT thread-safe. Single-threaded access on matching thread.
public final class DormantPegList {

    /// Sub-array index for bid-peg orders.
    public static final int IDX_BID_PEG       = 0;
    /// Sub-array index for ask-peg orders.
    public static final int IDX_ASK_PEG       = 1;
    /// Sub-array index for mid-peg orders.
    public static final int IDX_MID_PEG       = 2;
    /// Sub-array index for market-peg buy orders.
    public static final int IDX_MARKET_BUY    = 3;
    /// Sub-array index for market-peg sell orders.
    public static final int IDX_MARKET_SELL   = 4;
    /// Sub-array index for last-trade peg orders (T-0065). Repriced on
    /// every print rather than on BBO change.
    public static final int IDX_LAST_PEG      = 5;
    /// Number of sub-arrays.
    static final int SUB_ARRAY_COUNT          = 6;

    // [subArrayIndex][slot] = orderId
    private final long[][] dormantIds;
    // current fill level per sub-array
    private final int[]    sizes;
    private final Long2ObjectHashMap<DormantEntry> index;
    private final DormantEntryPool entryPool;

    /// Creates a dormant peg list.
    ///
    /// @param capacity maximum dormant orders per sub-array
    /// @param entryPoolArg pool of `DormantEntry` instances
    public DormantPegList(final int capacity, final DormantEntryPool entryPoolArg) {
        dormantIds = new long[SUB_ARRAY_COUNT][capacity];
        sizes      = new int[SUB_ARRAY_COUNT];
        index      = new Long2ObjectHashMap<>(capacity * 2, 0.6f);
        this.entryPool = entryPoolArg;
    }

    /// Adds a dormant order.
    ///
    /// @param orderId the order ID
    /// @param pegType the peg type wire value
    /// @param side the side wire value
    /// @param dormancyReason the dormancy reason code
    /// @return `false` if the entry pool is exhausted
    public boolean addDormant(final long orderId, final byte pegType, final byte side, final byte dormancyReason) {
        DormantEntry entry = entryPool.claim();
        if (entry == null) {
            return false;
        }
        int subIdx = resolveSubIndex(pegType, side);
        int slot = sizes[subIdx];
        if (slot == dormantIds[subIdx].length) {
            // T-0202: pre-sized per instrument; grow rather than fail (allocates — rare).
            dormantIds[subIdx] = Arrays.copyOf(dormantIds[subIdx], Math.max(16, dormantIds[subIdx].length * 2));
        }
        dormantIds[subIdx][slot] = orderId;
        sizes[subIdx] = slot + 1;

        entry.orderId(orderId);
        entry.pegType(pegType);
        entry.side(side);
        entry.dormancyReason(dormancyReason);
        entry.subArraySlot(slot);

        index.put(orderId, entry);
        return true;
    }

    /// Removes a dormant order (cancel or activation).
    ///
    /// @param orderId the order ID to remove
    /// @return the `DormantEntry`, or `null` if not found
    public @Nullable DormantEntry remove(final long orderId) {
        DormantEntry entry = index.remove(orderId);
        if (entry == null) {
            return null;
        }

        int subIdx = resolveSubIndex(entry.pegType(), entry.side());
        int slot = entry.subArraySlot();
        int lastSlot = sizes[subIdx] - 1;

        if (slot < lastSlot) {
            // Swap-remove: move last element into the vacated slot
            long movedOrderId = dormantIds[subIdx][lastSlot];
            dormantIds[subIdx][slot] = movedOrderId;
            DormantEntry movedEntry = index.get(movedOrderId);
            if (movedEntry != null) {
                movedEntry.subArraySlot(slot);
            }
        }
        sizes[subIdx] = lastSlot;
        return entry;
    }

    /// T-0210: writes the dormant peg orders to a venue snapshot, each sub-array in slot order.
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        for (int sub = 0; sub < SUB_ARRAY_COUNT; sub++) {
            out.putInt(sizes[sub]);
            for (int slot = 0; slot < sizes[sub]; slot++) {
                DormantEntry entry = index.get(dormantIds[sub][slot]);
                out.putLong(entry.orderId()).putInt(entry.pegType()).putInt(entry.side())
                        .putInt(entry.dormancyReason());
            }
        }
    }

    /// T-0210: restores the section written by [#writeSnapshot] into this (empty) list; appending
    /// in slot order reproduces every slot.
    ///
    /// @param in the snapshot
    void restoreSnapshot(final SnapshotBuffer in) {
        for (int sub = 0; sub < SUB_ARRAY_COUNT; sub++) {
            int size = in.getInt();
            for (int slot = 0; slot < size; slot++) {
                long orderId = in.getLong();
                byte pegType = (byte) in.getInt();
                byte side = (byte) in.getInt();
                byte reason = (byte) in.getInt();
                if (!addDormant(orderId, pegType, side, reason)) {
                    throw new IllegalStateException("Dormant-entry pool exhausted restoring a snapshot");
                }
            }
        }
    }

    /// Releases a previously removed entry back to the pool.
    ///
    /// @param entry the entry to release
    public void releaseEntry(final DormantEntry entry) {
        entryPool.release(entry);
    }

    /// Returns `true` if orderId is currently dormant.
    ///
    /// @param orderId the order ID to check
    /// @return `true` if the order is dormant
    public boolean contains(final long orderId) {
        return index.containsKey(orderId);
    }

    /// Returns the `DormantEntry` for an orderId, or `null`.
    ///
    /// @param orderId the order ID to look up
    /// @return the entry, or `null` if not dormant
    public DormantEntry get(final long orderId) {
        return index.get(orderId);
    }

    /// Returns the number of dormant orders in a sub-array.
    ///
    /// @param subArrayIndex the sub-array index
    /// @return the count of dormant orders
    public int sizeOf(final int subArrayIndex) {
        return sizes[subArrayIndex];
    }

    /// Returns the total number of dormant orders.
    ///
    /// @return total dormant order count
    public int totalSize() {
        int total = 0;
        for (final int s : sizes) {
            total += s;
        }
        return total;
    }

    /// Returns the raw orderId array for iteration.
    ///
    /// @param subArrayIndex the sub-array index
    /// @return the raw `long[]` of order IDs
    public long[] subArray(final int subArrayIndex) {
        return dormantIds[subArrayIndex];
    }

    /// Clear all dormant orders without releasing entries to pool.
    public void clear() {
        for (int i = 0; i < SUB_ARRAY_COUNT; i++) {
            sizes[i] = 0;
        }
        index.clear();
    }

    /// Returns `true` if there are no dormant orders.
    ///
    /// @return `true` if empty
    public boolean isEmpty() {
        return totalSize() == 0;
    }

    /// Resolves the sub-array index for a given peg type and side.
    static int resolveSubIndex(final byte pegType, final byte side) {
        return switch (pegType) {
            // BID_PEG
            case 1 -> IDX_BID_PEG;
            // ASK_PEG
            case 2 -> IDX_ASK_PEG;
            // MID_PEG
            case 3 -> IDX_MID_PEG;
            // MARKET_PEG
            case 4 -> side == 0 ? IDX_MARKET_BUY : IDX_MARKET_SELL;
            // LAST_PEG (T-0065)
            case 5 -> IDX_LAST_PEG;
            // fallback (should not occur)
            default -> IDX_BID_PEG;
        };
    }
}
