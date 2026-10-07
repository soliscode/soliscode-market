package com.soliscode.market.matching;

import java.util.function.Consumer;

import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.collections.LongArrayList;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.EntryPolicy;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TradingState;

/// Per-instrument staging queue for auction-only order types
/// (`OrderType.MOO`, `OrderType.LOO`, `OrderType.MOC`, `OrderType.LOC`)
/// submitted under `EntryPolicy.STAGED` outside the authoritative auction
/// entry window.
///
/// Two FIFO partitions are maintained side by side:
///
///   * **Opening-bound** — orders accepted before the matching layer reaches
///     `PRE_OPEN`; drained at the `CLOSED -> PRE_OPEN` transition.
///   * **Closing-bound** — orders accepted before the matching layer reaches
///     `PRE_CLOSE`; drained at the `CONTINUOUS -> PRE_CLOSE` transition.
///
/// Each partition pairs:
///
///   * a `Long2ObjectHashMap<OrderEntry>` keyed by `orderId` for O(1)
///     lookup / membership / removal;
///   * a `LongArrayList` of `orderId` recording insertion order so the drain
///     replays orders FIFO.
///
/// Removal is O(1) on the map and O(1) on the list (tombstone — the list
/// entry is left in place; the absence from the map signals the gap).
/// When the tombstone count exceeds half the live partition size, an in-place
/// compaction pass walks the list, copies live IDs forward, and truncates.
///
/// Thread safety: NOT thread-safe. Single-threaded access from the owning
/// `InstrumentProcessor` matching thread.
///
/// Allocation discipline: every backing structure is sized at construction.
/// `addOpening`, `addClosing`, `remove`, `contains`, `size`, `sizeOpening`,
/// and `sizeClosing` perform no per-call allocation. `drainOpening` and
/// `drainClosing` invoke a caller-supplied (pre-allocated) `Consumer<OrderEntry>`;
/// the queue itself does not allocate during the drain. Compaction performs
/// no allocation.
///
/// Drain ownership: each drain transfers ownership of the `OrderEntry` to the
/// supplied sink. The sink is responsible for either successfully inserting
/// the entry into the order book (in which case the book owns it) or releasing
/// it back to the `OrderEntryPool` (e.g., on residual expiry). The queue does
/// not release entries to any pool — `clear()` simply discards references.
final class AuctionPendingQueue {

    /// Routing decision returned by `route(...)` for auction-only orderTypes
    /// (TD-7, TD-8). `BOOK` accepts via the existing book path; `QUEUE` stages
    /// in `AuctionPendingQueue`; `REJECT` issues an `OrdRejReason=4` rejection.
    enum RoutingDecision { BOOK, QUEUE, REJECT }

    private final Long2ObjectHashMap<OrderEntry> openingBound;
    private final Long2ObjectHashMap<OrderEntry> closingBound;
    private final LongArrayList openingOrder;
    private final LongArrayList closingOrder;

    private int openingTombstoneCount;
    private int closingTombstoneCount;

    /// Constructs an empty pending queue with internal structures pre-sized
    /// for `pendingQueueCapacity` simultaneous live entries per partition.
    /// The map load-factor is 0.6f to match the rest of the matching layer.
    ///
    /// @param pendingQueueCapacity expected maximum live entries per partition
    AuctionPendingQueue(final int pendingQueueCapacity) {
        int capacity = Math.max(16, pendingQueueCapacity);
        this.openingBound = new Long2ObjectHashMap<>(capacity * 2, 0.6f);
        this.closingBound = new Long2ObjectHashMap<>(capacity * 2, 0.6f);
        this.openingOrder = new LongArrayList(capacity, Long.MIN_VALUE);
        this.closingOrder = new LongArrayList(capacity, Long.MIN_VALUE);
    }

    /// Decides whether a NEW_ORDER for an auction-only `orderType` should be
    /// accepted into the book, queued in the pending queue, or rejected. See
    /// F-035 Rules POL-1 / POL-2 and ADR 018.
    ///
    /// Pure function of `(orderType, state, subPhase, policy)` — no allocation.
    ///
    /// @param orderType the wire value of the OrderType under test
    /// @param state current trading state
    /// @param subPhase current auction sub-phase
    /// @param policy the venue-wide `EntryPolicy`
    /// @return the routing decision
    static RoutingDecision route(final int orderType, final TradingState state,
                                 final AuctionSubPhase subPhase, final EntryPolicy policy) {
        boolean isOpening = orderType == OrderType.MOO.wireValue()
                || orderType == OrderType.LOO.wireValue();
        boolean isClosing = orderType == OrderType.MOC.wireValue()
                || orderType == OrderType.LOC.wireValue();
        if (!isOpening && !isClosing) {
            return RoutingDecision.BOOK;
        }
        if (policy == EntryPolicy.STRICT) {
            if (isOpening) {
                boolean inWindow = state == TradingState.PRE_OPEN
                    || (state == TradingState.OPENING_AUCTION
                            && subPhase == AuctionSubPhase.COLLECTING);
                return inWindow ? RoutingDecision.BOOK : RoutingDecision.REJECT;
            }
            boolean inWindow = state == TradingState.PRE_CLOSE
                || (state == TradingState.CLOSING_AUCTION
                        && subPhase == AuctionSubPhase.COLLECTING);
            return inWindow ? RoutingDecision.BOOK : RoutingDecision.REJECT;
        }
        // STAGED policy
        if (state == TradingState.CLOSED || state == TradingState.HALTED
                || state == TradingState.SUSPENDED) {
            return RoutingDecision.REJECT;
        }
        if (subPhase == AuctionSubPhase.UNCROSSING) {
            return RoutingDecision.REJECT;
        }
        if (isOpening && (state == TradingState.PRE_OPEN
                || (state == TradingState.OPENING_AUCTION
                        && subPhase == AuctionSubPhase.COLLECTING))) {
            return RoutingDecision.BOOK;
        }
        if (isClosing && (state == TradingState.PRE_CLOSE
                || (state == TradingState.CLOSING_AUCTION
                        && subPhase == AuctionSubPhase.COLLECTING))) {
            return RoutingDecision.BOOK;
        }
        return RoutingDecision.QUEUE;
    }


    /// Adds `entry` to the opening-bound partition. The entry must not already
    /// be present in either partition — duplicate orderIds are rejected by the
    /// caller (`InstrumentProcessor`) before reaching this method.
    ///
    /// @param orderId the order identifier
    /// @param entry the resting `OrderEntry` to stage
    void addOpening(final long orderId, final OrderEntry entry) {
        openingBound.put(orderId, entry);
        openingOrder.addLong(orderId);
    }

    /// Adds `entry` to the closing-bound partition. See `addOpening` for
    /// duplicate-handling semantics.
    ///
    /// @param orderId the order identifier
    /// @param entry the resting `OrderEntry` to stage
    void addClosing(final long orderId, final OrderEntry entry) {
        closingBound.put(orderId, entry);
        closingOrder.addLong(orderId);
    }

    /// Removes the entry with `orderId` from whichever partition holds it.
    /// Increments the tombstone counter for the affected partition; if the
    /// tombstone count then exceeds half the partition's live size, runs an
    /// in-place compaction pass over the matching `LongArrayList`.
    ///
    /// @param orderId the order identifier to remove
    /// @return the removed `OrderEntry`, or `null` if not present in either
    ///         partition
    @Nullable OrderEntry remove(final long orderId) {
        OrderEntry removed = openingBound.remove(orderId);
        if (removed != null) {
            openingTombstoneCount++;
            int liveSize = openingBound.size();
            if (openingTombstoneCount > liveSize / 2) {
                compact(openingOrder, openingBound);
                openingTombstoneCount = 0;
            }
            return removed;
        }
        removed = closingBound.remove(orderId);
        if (removed != null) {
            closingTombstoneCount++;
            int liveSize = closingBound.size();
            if (closingTombstoneCount > liveSize / 2) {
                compact(closingOrder, closingBound);
                closingTombstoneCount = 0;
            }
            return removed;
        }
        return null;
    }

    /// T-0210: writes the staged entries to a venue snapshot — each partition's live entries in
    /// staging order (tombstones dropped).
    ///
    /// @param out the snapshot
    void writeSnapshot(final SnapshotBuffer out) {
        writePartition(out, openingOrder, openingBound);
        writePartition(out, closingOrder, closingBound);
    }

    /// T-0210: restores the section written by [#writeSnapshot] into this (empty) queue.
    ///
    /// @param in the snapshot
    /// @param entryPool the engine's book-entry pool
    void restoreSnapshot(final SnapshotBuffer in, final OrderEntryPool entryPool) {
        int opening = in.getInt();
        for (int i = 0; i < opening; i++) {
            OrderEntry entry = SnapshotSections.readEntry(in, entryPool);
            addOpening(entry.orderId(), entry);
        }
        int closing = in.getInt();
        for (int i = 0; i < closing; i++) {
            OrderEntry entry = SnapshotSections.readEntry(in, entryPool);
            addClosing(entry.orderId(), entry);
        }
    }

    private static void writePartition(final SnapshotBuffer out, final LongArrayList order,
            final Long2ObjectHashMap<OrderEntry> live) {
        out.putInt(live.size());
        for (int i = 0; i < order.size(); i++) {
            OrderEntry entry = live.get(order.getLong(i));
            if (entry != null) {
                SnapshotSections.writeEntry(out, entry);
            }
        }
    }

    /// Returns `true` if `orderId` is present in either partition.
    ///
    /// @param orderId the order identifier to test
    /// @return `true` when present in opening- or closing-bound partition
    boolean contains(final long orderId) {
        return openingBound.containsKey(orderId) || closingBound.containsKey(orderId);
    }

    /// Returns the total number of live entries across both partitions.
    /// Excludes tombstones — i.e., reflects actual `OrderEntry` instances
    /// still tracked, not the underlying `LongArrayList` length.
    ///
    /// @return total live entry count
    int size() {
        return openingBound.size() + closingBound.size();
    }

    /// Returns the live entry count for the opening-bound partition.
    ///
    /// @return opening-bound size
    int sizeOpening() {
        return openingBound.size();
    }

    /// Returns the live entry count for the closing-bound partition.
    ///
    /// @return closing-bound size
    int sizeClosing() {
        return closingBound.size();
    }

    /// Drains the opening-bound partition to `sink` in FIFO order. Each live
    /// entry is removed from the internal map before `sink.accept(entry)` is
    /// invoked — ownership of the `OrderEntry` transfers to the sink. After
    /// the drain, both `openingOrder` and `openingBound` are empty and the
    /// tombstone counter is reset.
    ///
    /// Tombstones (orderIds present in the list but absent from the map
    /// because of a prior `remove`) are skipped without invoking the sink.
    ///
    /// The queue does NOT release entries to `OrderEntryPool`; the sink is
    /// responsible for the entry's downstream lifecycle.
    ///
    /// @param sink consumer that receives each live `OrderEntry`; must be
    ///             pre-allocated by the caller (no per-drain lambda allocation)
    void drainOpening(final Consumer<OrderEntry> sink) {
        int n = openingOrder.size();
        for (int i = 0; i < n; i++) {
            long id = openingOrder.getLong(i);
            OrderEntry entry = openingBound.remove(id);
            if (entry != null) {
                sink.accept(entry);
            }
        }
        openingOrder.clear();
        openingBound.clear();
        openingTombstoneCount = 0;
    }

    /// Drains the closing-bound partition to `sink`. Symmetric to
    /// `drainOpening`.
    ///
    /// @param sink consumer that receives each live `OrderEntry`
    void drainClosing(final Consumer<OrderEntry> sink) {
        int n = closingOrder.size();
        for (int i = 0; i < n; i++) {
            long id = closingOrder.getLong(i);
            OrderEntry entry = closingBound.remove(id);
            if (entry != null) {
                sink.accept(entry);
            }
        }
        closingOrder.clear();
        closingBound.clear();
        closingTombstoneCount = 0;
    }

    /// Clears all four backing structures and resets both tombstone counters
    /// without invoking any sink. Does NOT release `OrderEntry` instances
    /// to `OrderEntryPool` — the caller is responsible for the pool lifecycle
    /// of any entries dropped by this call.
    void clear() {
        openingBound.clear();
        closingBound.clear();
        openingOrder.clear();
        closingOrder.clear();
        openingTombstoneCount = 0;
        closingTombstoneCount = 0;
    }

    /// In-place compaction: walks `order`, copies orderIds still present in
    /// `live` toward the front, and truncates the list to the new live count.
    /// O(n) over the list; performs no allocation.
    private static void compact(final LongArrayList order, final Long2ObjectHashMap<OrderEntry> live) {
        int n = order.size();
        int writeIdx = 0;
        for (int readIdx = 0; readIdx < n; readIdx++) {
            long id = order.getLong(readIdx);
            if (live.containsKey(id)) {
                if (writeIdx != readIdx) {
                    order.setLong(writeIdx, id);
                }
                writeIdx++;
            }
        }
        // Drop the tail; LongArrayList.removeAt(int) truncates without
        // releasing capacity. Walks backwards to avoid shifting cost.
        while (order.size() > writeIdx) {
            order.removeAt(order.size() - 1);
        }
    }
}
