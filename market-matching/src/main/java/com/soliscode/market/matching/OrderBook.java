/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.SortedLongKeyMap;

/// Wraps `SortedLongKeyMap``<ArrayDeque<OrderEntry>>` for one side of the
/// order book (bids or asks).
///
/// Bid side uses inverted keys (`Long.MAX_VALUE - price`) so that the best bid
/// (highest price) appears at index 0 in ascending key order.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
public final class OrderBook {

    private final SortedLongKeyMap<ArrayDeque<OrderEntry>> levels;
    private final ArrayDequePool<OrderEntry> dequePool;
    // true for bids
    private final boolean invertedKeys;
    /// T-0266: a level's orders, copied for [#depthSnapshot]; grows with the deepest level.
    private @Nullable OrderEntry[] levelScratch = new OrderEntry[16];

    /// Creates an order book side.
    ///
    /// @param maxLevels maximum number of distinct price levels
    /// @param dequePoolArg shared pool of `ArrayDeque` instances
    /// @param invertedKeysArg `true` for bids (inverted key ordering)
    public OrderBook(final int maxLevels, final ArrayDequePool<OrderEntry> dequePoolArg,
                     final boolean invertedKeysArg) {
        this.levels = new SortedLongKeyMap<>(maxLevels);
        this.dequePool = dequePoolArg;
        this.invertedKeys = invertedKeysArg;
    }

    // -------------------------------------------------------------------------
    // Write operations
    // -------------------------------------------------------------------------

    /// Returns whether an order can rest at `price` (T-0222): the level already exists, or the
    /// level pool has a free level. The pool is the instrument's price-level limit, shared by
    /// both sides of its book. Every path that rests an order checks this (or [#canMoveLevel])
    /// first and deals with a `false` in its own way; [#insert] is never asked for a level the
    /// book cannot create.
    ///
    /// @param price the price the order would rest at
    /// @return `false` if resting there would need a level the book cannot create
    public boolean canRestAt(final long price) {
        return levels.get(toKey(price)) != null || dequePool.hasFree();
    }

    /// Inserts an order at the tail of its price level. Claims a deque from the pool
    /// if this is a new price level. The caller must have established that the order can
    /// rest ([#canRestAt], [#canMoveLevel]); a level the book cannot create is a defect in the
    /// caller and throws.
    ///
    /// @param entry the order entry to insert
    public void insert(final OrderEntry entry) {
        long key = toKey(entry.price());
        ArrayDeque<OrderEntry> deque = levels.get(key);
        if (deque == null) {
            deque = dequePool.claim();
            if (deque == null) {
                throw new PoolExhaustedException("Price-level limit reached: cannot create a level at "
                        + entry.price() + " for order " + entry.orderId()
                        + " (the caller did not check OrderBook.canRestAt)");
            }
            levels.put(key, deque);
        }
        deque.addLast(entry);
    }

    /// Returns whether an order resting at `fromPrice` can be re-rested at `toPrice` without
    /// exceeding the book's price-level limit (T-0219): the target level already exists, the
    /// level pool has a free level, or the order is alone at its current level (which is
    /// released when the order leaves it). Lets a cancel/replace be refused before the order is
    /// taken out of the book.
    ///
    /// @param fromPrice the order's current price
    /// @param toPrice the price it would rest at
    /// @return `false` if resting at `toPrice` would need a level the book cannot create
    public boolean canMoveLevel(final long fromPrice, final long toPrice) {
        if (levels.get(toKey(toPrice)) != null || dequePool.hasFree()) {
            return true;
        }
        ArrayDeque<OrderEntry> current = levels.get(toKey(fromPrice));
        return current != null && current.size() == 1;
    }

    /// Removes a specific order by orderId from the given price level. Returns the deque to
    /// the pool if the level empties.
    ///
    /// @param orderId the order ID to remove
    /// @param price the price of the order
    ///
    /// @return the removed `OrderEntry`, or `null` if not found
    public @Nullable OrderEntry remove(final long orderId, final long price) {
        long key = toKey(price);
        ArrayDeque<OrderEntry> deque = levels.get(key);
        if (deque == null) {
            return null;
        }

        OrderEntry found = null;
        for (final OrderEntry e : deque) {
            if (e.orderId()
                    == orderId) {
                found = e;
                break;
            }
        }
        if (found == null) {
            return null;
        }

        deque.remove(found);
        if (deque.isEmpty()) {
            levels.remove(key);
            dequePool.release(deque);
        }
        return found;
    }

    /// Updates the quantity of an existing order in place, preserving its price-time priority.
    /// Used by cancel/replace for quantity-down (same price) to keep the order's queue position.
    ///
    /// @param orderId the order ID to update
    /// @param price the price of the order (to locate the price level)
    /// @param newQty the new quantity (must be positive)
    ///
    /// @return `true` if the entry was found and updated, `false` otherwise
    public boolean updateQuantityInPlace(final long orderId, final long price, final long newQty) {
        long key = toKey(price);
        ArrayDeque<OrderEntry> deque = levels.get(key);
        if (deque == null) {
            return false;
        }
        for (final OrderEntry e : deque) {
            if (e.orderId() == orderId) {
                e.quantity(newQty);
                return true;
            }
        }
        return false;
    }

    /// Finds an order by orderId via linear scan across all price levels, leaving it where it is.
    /// For low-frequency paths (auction uncrossing) where the price is not known.
    ///
    /// @param orderId the order ID to find
    /// @return the `OrderEntry`, or `null` if not found
    public @Nullable OrderEntry findById(final long orderId) {
        for (int i = 0; i < levels.size(); i++) {
            for (final OrderEntry e : levels.valueAt(i)) {
                if (e.orderId() == orderId) {
                    return e;
                }
            }
        }
        return null;
    }

    /// Removes a specific order by orderId via linear scan across all price levels.
    /// Acceptable for low-frequency paths (auction uncrossing) where the price is not known.
    /// Returns the deque to the pool if the level empties.
    ///
    /// @param orderId the order ID to remove
    /// @return the removed `OrderEntry`, or `null` if not found
    public @Nullable OrderEntry removeById(final long orderId) {
        for (int i = 0; i < levels.size(); i++) {
            ArrayDeque<OrderEntry> deque = levels.valueAt(i);
            OrderEntry found = null;
            for (final OrderEntry e : deque) {
                if (e.orderId() == orderId) {
                    found = e;
                    break;
                }
            }
            if (found != null) {
                deque.remove(found);
                if (deque.isEmpty()) {
                    long key = levels.keyAt(i);
                    levels.remove(key);
                    dequePool.release(deque);
                }
                return found;
            }
        }
        return null;
    }

    /// Peeks at (but does not remove) the head order at the best price level.
    ///
    /// @return the head `OrderEntry`, or `null` if the book is empty
    public @Nullable OrderEntry peekBest() {
        if (levels.isEmpty()) {
            return null;
        }
        ArrayDeque<OrderEntry> deque = levels.firstValue();
        return deque.isEmpty() ? null : deque.peekFirst();
    }

    /// Removes and returns the head order at the best price level.
    /// Removes the level from the map and returns the deque to the pool if it empties.
    ///
    /// @return the removed head `OrderEntry`, or `null` if the book is empty
    public @Nullable OrderEntry pollBest() {
        if (levels.isEmpty()) {
            return null;
        }
        long key = levels.firstKey();
        ArrayDeque<OrderEntry> deque = levels.get(key);
        if (deque == null || deque.isEmpty()) {
            return null;
        }

        OrderEntry entry = deque.pollFirst();
        if (deque.isEmpty()) {
            levels.remove(key);
            dequePool.release(deque);
        }
        return entry;
    }

    // -------------------------------------------------------------------------
    // Read operations
    // -------------------------------------------------------------------------

    /// Returns the best price, or `Long.MIN_VALUE` if empty.
    ///
    /// @return best price (highest bid or lowest ask)
    public long bestPrice() {
        if (levels.isEmpty()) {
            return Long.MIN_VALUE;
        }
        long key = levels.firstKey();
        return invertedKeys ? Long.MAX_VALUE - key : key;
    }

    /// Returns `true` if the book has no resting orders.
    ///
    /// @return `true` if empty
    public boolean isEmpty() {
        return levels.isEmpty();
    }

    /// Returns the underlying level map (read-only).
    ///
    /// @return the `SortedLongKeyMap` of price levels
    public SortedLongKeyMap<ArrayDeque<OrderEntry>> levels() {
        return levels;
    }

    /// Returns the total number of resting orders across all levels.
    ///
    /// @return total resting order count
    public int orderCount() {
        int count = 0;
        for (int i = 0; i < levels.size(); i++) {
            count += levels.valueAt(i).size();
        }
        return count;
    }

    /// Iterates levels in price-priority order (best first) for sweep traversal.
    /// No Iterator object is allocated.
    ///
    /// @param consumer receives (mapKey, deque) for each level; do not modify the map during iteration
    public void forEachLevel(final BiConsumer<Long, ArrayDeque<OrderEntry>> consumer) {
        for (int i = 0; i < levels.size(); i++) {
            consumer.accept(levels.keyAt(i), levels.valueAt(i));
        }
    }

    /// Fills depth snapshot arrays. Prices are in price-priority order (best first).
    /// For bids, prices are un-inverted (actual prices).
    ///
    /// @param depth maximum levels to include
    /// @param prices output array for prices; length must be >= depth
    /// @param quantities output array for aggregate quantities; length must be >= depth
    ///
    /// T-0266: allocation-free without relying on escape analysis, which removed the levels'
    /// iterators in some compilations only (a matching cluster member snapshots its book on every
    /// change, for market data): each level is copied into a reusable array, grown only when a level
    /// is deeper than any before.
    ///
    /// @return the number of levels actually written (min of depth and current level count)
    public int depthSnapshot(final int depth, final long[] prices, final long[] quantities) {
        int count = Math.min(depth, levels.size());
        for (int i = 0; i < count; i++) {
            long key = levels.keyAt(i);
            long price = invertedKeys ? Long.MAX_VALUE - key : key;
            ArrayDeque<OrderEntry> deque = levels.valueAt(i);
            int size = deque.size();
            if (size > levelScratch.length) {
                levelScratch = new @Nullable OrderEntry[Math.max(size, levelScratch.length * 2)];
            }
            @Nullable OrderEntry[] entries = deque.toArray(levelScratch);
            long qty = 0;
            for (int e = 0; e < size; e++) {
                OrderEntry entry = Objects.requireNonNull(entries[e]);
                qty += entry.displayQty() > 0 ? entry.displayQty() : entry.quantity();
                entries[e] = null;
            }
            prices[i] = price;
            quantities[i] = qty;
        }
        return count;
    }

    /// Returns a deque to the pool. Used by the sweep engine when it removes all entries
    /// from a level via iterator and needs to clean up the empty deque.
    ///
    /// @param deque the empty deque to return to the pool
    public void returnDeque(final ArrayDeque<OrderEntry> deque) {
        deque.clear();
        dequePool.release(deque);
    }

    /// Removes all orders and price levels. Returns all deques to the pool.
    /// Does NOT return OrderEntry instances to the OrderEntryPool — the caller
    /// is responsible for pool management of order entries.
    public void clear() {
        for (int i = 0; i < levels.size(); i++) {
            ArrayDeque<OrderEntry> deque = levels.valueAt(i);
            deque.clear();
            dequePool.release(deque);
        }
        levels.clear();
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    private long toKey(final long price) {
        return invertedKeys ? Long.MAX_VALUE - price : price;
    }
}
