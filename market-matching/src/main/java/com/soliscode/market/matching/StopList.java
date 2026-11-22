/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.agrona.collections.Long2ObjectHashMap;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.SortedLongKeyMap;

/// Manages resting stop and stop-limit orders for a single instrument, indexed by trigger price.
/// Checked after every fill sweep.
///
/// Trigger conditions:
///
///   - Buy stops: triggered when `highPx >= stopPrice`
///   - Sell stops: triggered when `lowPx <= stopPrice`
///
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
public final class StopList {

    // Buy stops: key = stopPrice ascending (lowest trigger first)
    private final SortedLongKeyMap<ArrayDeque<StopEntry>> buyStopsByPrice;

    // Sell stops: key = Long.MAX_VALUE - stopPrice (highest trigger price has lowest key → first in ascending order)
    private final SortedLongKeyMap<ArrayDeque<StopEntry>> sellStopsByPrice;

    // O(1) cancel lookup by orderId
    private final Long2ObjectHashMap<StopEntry> stopIndex;

    private final StopEntryPool entryPool;
    private final ArrayDequePool<StopEntry> dequePool;
    @SuppressWarnings("UnusedVariable") // reserved for cascade-limit enforcement
    private final int cascadeDepthLimit;

    // Pre-allocated triggered list (reused per checkTriggers call — cleared before use)
    private final List<StopEntry> triggeredList;

    /// Creates a stop list for one instrument.
    ///
    /// @param maxLevels max distinct stop price levels per side
    /// @param maxOrders max total stop orders
    /// @param entryPoolArg pre-allocated pool of `StopEntry` instances
    /// @param dequePoolArg pre-allocated pool of `ArrayDeque` instances
    /// @param cascadeDepthLimitArg max trigger cascade depth per sweep
    public StopList(final int maxLevels, final int maxOrders,
                    final StopEntryPool entryPoolArg,
                    final ArrayDequePool<StopEntry> dequePoolArg,
                    final int cascadeDepthLimitArg) {
        this.buyStopsByPrice = new SortedLongKeyMap<>(maxLevels);
        this.sellStopsByPrice = new SortedLongKeyMap<>(maxLevels);
        this.stopIndex = new Long2ObjectHashMap<>(maxOrders * 2, 0.6f);
        this.entryPool = entryPoolArg;
        this.dequePool = dequePoolArg;
        this.cascadeDepthLimit = cascadeDepthLimitArg;
        this.triggeredList = new ArrayList<>(cascadeDepthLimitArg * 4);
    }

    /// Claims a fresh (reset) `StopEntry` from the pool. Caller must populate
    /// the fields and then invoke `.add(StopEntry)`.
    ///
    /// @return a reset `StopEntry`, or `null` if the pool is exhausted
    public @Nullable StopEntry claim() {
        StopEntry e = entryPool.claim();
        if (e != null) {
            e.reset();
        }
        return e;
    }

    /// Adds a stop or stop-limit order to the appropriate side.
    ///
    /// @param entry the stop entry to add; must not be null
    public void add(final StopEntry entry) {
        // BUY
        if (entry.side()
                == 0) {
            addToMap(buyStopsByPrice, entry.stopPrice(), entry);
        } else {
            // SELL
            addToMap(sellStopsByPrice, Long.MAX_VALUE - entry.stopPrice(), entry);
        }
        stopIndex.put(entry.orderId(), entry);
    }

    /// Returns whether a stop order with this side and stop price can be added (T-0222): its
    /// stop-price level exists already, or the level pool has a free one. Checked before
    /// [#add], which throws when asked for a level it cannot create.
    ///
    /// @param side the order's side wire value (`0` buy)
    /// @param stopPrice the order's stop price
    /// @return `false` if the stop list cannot take another stop-price level
    public boolean canAdd(final int side, final long stopPrice) {
        boolean exists = side == 0
                ? buyStopsByPrice.get(stopPrice) != null
                : sellStopsByPrice.get(Long.MAX_VALUE - stopPrice) != null;
        return exists || dequePool.hasFree();
    }

    /// Removes a stop order by orderId.
    ///
    /// @param orderId the orderId to remove
    ///
    /// @return the removed `StopEntry`, or `null` if not found
    public @Nullable StopEntry remove(final long orderId) {
        StopEntry entry = stopIndex.remove(orderId);
        if (entry == null) {
            return null;
        }

        // BUY
        if (entry.side()
                == 0) {
            removeFromMap(buyStopsByPrice, entry.stopPrice(), orderId);
        } else {
            // SELL
            removeFromMap(sellStopsByPrice, Long.MAX_VALUE - entry.stopPrice(), orderId);
        }
        return entry;
    }

    /// Checks for triggered stops after a sweep.
    ///
    /// Buy stops: all entries with `stopPrice <= highPx`.
    /// Sell stops: all entries with `stopPrice >= lowPx`.
    /// Returns triggered entries in price-then-time priority order.
    ///
    /// @param highPx highest fill price in the sweep
    /// @param lowPx lowest fill price in the sweep
    ///
    /// @return list of triggered `StopEntry` instances (pre-allocated, cleared between calls)
    public List<StopEntry> checkTriggers(final long highPx, final long lowPx) {
        triggeredList.clear();

        // Buy stops: triggered when highPx >= stopPrice → collect all entries with key <= highPx
        for (int i = 0; i < buyStopsByPrice.size(); i++) {
            long key = buyStopsByPrice.keyAt(i);
            if (key <= highPx) {
                ArrayDeque<StopEntry> deque = buyStopsByPrice.valueAt(i);
                triggeredList.addAll(deque);
            } else {
                // ascending order — no more matches
                break;
            }
        }

        // Sell stops: triggered when lowPx <= stopPrice → key = Long.MAX_VALUE - stopPrice
        // A sell stop triggers when stopPrice >= lowPx, i.e., key <= Long.MAX_VALUE - lowPx
        long sellKeyThreshold = Long.MAX_VALUE - lowPx;
        for (int i = 0; i < sellStopsByPrice.size(); i++) {
            long key = sellStopsByPrice.keyAt(i);
            if (key <= sellKeyThreshold) {
                ArrayDeque<StopEntry> deque = sellStopsByPrice.valueAt(i);
                triggeredList.addAll(deque);
            } else {
                break;
            }
        }

        return triggeredList;
    }

    /// Removes all triggered entries from the stop lists and index.
    ///
    /// @param triggered the entries to remove
    public void removeTriggered(final List<StopEntry> triggered) {
        for (final StopEntry entry : triggered) {
            remove(entry.orderId());
        }
    }

    /// Returns count of stops in TRIGGERED_PENDING state.
    ///
    /// @return the triggered-pending count
    public int getTriggeredPendingCount() {
        int count = 0;
        for (final StopEntry e : stopIndex.values()) {
            if (e.state()
                    == StopEntry.TRIGGERED_PENDING) {
                count++;
            }
        }
        return count;
    }

    /// Collects all entries with state `StopEntry.TRIGGERED_PENDING` into the
    /// provided pre-allocated list. Called on lease acquisition (promotion to primary)
    /// so the new primary can submit synthetic commands for stops that triggered
    /// while in standby mode.
    ///
    /// The output list is cleared before use. No allocation occurs (the caller
    /// pre-allocates the list).
    ///
    /// @param out pre-allocated list to receive triggered-pending entries
    public void collectTriggeredPending(final List<StopEntry> out) {
        out.clear();
        for (final StopEntry e : stopIndex.values()) {
            if (e.state() == StopEntry.TRIGGERED_PENDING) {
                out.add(e);
            }
        }
    }

    /// Returns `true` if a stop order with the given ID exists.
    ///
    /// @param orderId the order ID to check
    /// @return `true` if found
    public boolean containsOrder(final long orderId) {
        return stopIndex.containsKey(orderId);
    }

    /// Returns `true` if there are no resting stop orders.
    ///
    /// @return `true` if empty
    public boolean isEmpty() {
        return stopIndex.isEmpty();
    }

    /// Returns the total number of resting stop orders.
    ///
    /// @return the stop order count
    public int size() {
        return stopIndex.size();
    }

    /// Removes all stop entries from both sides. Returns deques to the pool and
    /// entries to the entry pool. Clears the stopIndex.
    public void clear() {
        clearMap(buyStopsByPrice);
        clearMap(sellStopsByPrice);
        stopIndex.clear();
        triggeredList.clear();
    }

    /// T-0210: writes every stop to a venue snapshot — buy side then sell side, each in trigger
    /// priority and, within a price, time priority (the order [#add] rebuilds).
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        out.putInt(stopIndex.size());
        writeSide(out, buyStopsByPrice);
        writeSide(out, sellStopsByPrice);
    }

    /// T-0210: restores the section written by [#writeSnapshot] into this (empty) stop list.
    ///
    /// @param in the snapshot
    void restoreSnapshot(final SnapshotBuffer in) {
        int count = in.getInt();
        for (int i = 0; i < count; i++) {
            StopEntry stop = claim();
            if (stop == null) {
                throw new IllegalStateException("Stop-entry pool exhausted restoring a snapshot");
            }
            add(SnapshotSections.readStop(in, stop));
        }
    }

    private static void writeSide(final SnapshotBuffer out, final SortedLongKeyMap<ArrayDeque<StopEntry>> side) {
        for (int i = 0; i < side.size(); i++) {
            for (final StopEntry stop : side.valueAt(i)) {
                SnapshotSections.writeStop(out, stop);
            }
        }
    }

    /// Iterates all stop entries across both sides in no particular order.
    /// Used by `SnapshotWriter` for snapshot serialization. No allocation.
    ///
    /// @param consumer receives each `StopEntry`
    public void forEachStop(final Consumer<StopEntry> consumer) {
        for (final StopEntry entry : stopIndex.values()) {
            consumer.accept(entry);
        }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private void clearMap(final SortedLongKeyMap<ArrayDeque<StopEntry>> map) {
        for (int i = 0; i < map.size(); i++) {
            ArrayDeque<StopEntry> deque = map.valueAt(i);
            for (final StopEntry entry : deque) {
                entryPool.release(entry);
            }
            deque.clear();
            dequePool.release(deque);
        }
        map.clear();
    }


    private void addToMap(final SortedLongKeyMap<ArrayDeque<StopEntry>> map, final long key, final StopEntry entry) {
        ArrayDeque<StopEntry> deque = map.get(key);
        if (deque == null) {
            deque = dequePool.claim();
            if (deque == null) {
                throw new PoolExhaustedException("ArrayDequePool exhausted for stop list");
            }
            map.put(key, deque);
        }
        deque.addLast(entry);
    }

    private void removeFromMap(final SortedLongKeyMap<ArrayDeque<StopEntry>> map, final long key, final long orderId) {
        ArrayDeque<StopEntry> deque = map.get(key);
        if (deque == null) {
            return;
        }

        deque.removeIf(e -> e.orderId() == orderId);
        if (deque.isEmpty()) {
            map.remove(key);
            dequePool.release(deque);
        }
    }
}
