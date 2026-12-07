/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;

import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.collections.LongArrayList;

/// T-0210: codecs for the records a venue snapshot is made of — book entries, stop entries, order
/// states and the per-participant order-id indexes. The owning classes (`OrderManager`,
/// `ClobMatchingEngine`, `StopList`, …) compose them into their own sections.
///
/// Thread safety: stateless.
final class SnapshotSections {

    private SnapshotSections() {
    }

    /// Writes one book entry.
    ///
    /// @param out the snapshot
    /// @param entry the entry
    static void writeEntry(final SnapshotBuffer out, final OrderEntry entry) {
        out.putLong(entry.orderId())
                .putLong(entry.price())
                .putLong(entry.quantity())
                .putTime(entry.entryNanos())
                .putInt(entry.accountId())
                .putInt(entry.firmId())
                .putLong(entry.displayQty())
                .putLong(entry.minQty())
                .putInt(entry.orderType())
                .putInt(entry.side())
                .putInt(entry.sessionId()); // T-0522 (venue snapshot version 4)
    }

    /// Reads one book entry into a claimed `entry`.
    ///
    /// @param in the snapshot
    /// @param entry the entry to fill
    /// @return `entry`
    static OrderEntry readEntry(final SnapshotBuffer in, final OrderEntry entry) {
        return entry.orderId(in.getLong())
                .price(in.getLong())
                .quantity(in.getLong())
                .entryNanos(in.getLong())
                .accountId(in.getInt())
                .firmId(in.getInt())
                .displayQty(in.getLong())
                .minQty(in.getLong())
                .orderType(in.getInt())
                .side(in.getInt())
                .sessionId(in.getInt());
    }

    /// Claims an entry from `pool` and reads it.
    ///
    /// @param in the snapshot
    /// @param pool the book-entry pool
    /// @return the restored entry
    static OrderEntry readEntry(final SnapshotBuffer in, final OrderEntryPool pool) {
        OrderEntry entry = pool.claim();
        if (entry == null) {
            throw new IllegalStateException("Order-entry pool exhausted restoring a snapshot");
        }
        return readEntry(in, entry);
    }

    /// Writes one stop entry.
    ///
    /// @param out the snapshot
    /// @param stop the stop entry
    static void writeStop(final SnapshotBuffer out, final StopEntry stop) {
        out.putLong(stop.orderId())
                .putLong(stop.stopPrice())
                .putInt(stop.orderType())
                .putLong(stop.limitPrice())
                .putInt(stop.side())
                .putLong(stop.quantity())
                .putInt(stop.accountId())
                .putInt(stop.firmId())
                .putInt(stop.sessionId())
                .putInt(stop.state())
                .putTime(stop.entryNanos())
                .putLong(stop.displayQty())
                .putLong(stop.minQty());
    }

    /// Reads one stop entry into a claimed `stop`.
    ///
    /// @param in the snapshot
    /// @param stop the stop entry to fill
    /// @return `stop`
    static StopEntry readStop(final SnapshotBuffer in, final StopEntry stop) {
        return stop.orderId(in.getLong())
                .stopPrice(in.getLong())
                .orderType(in.getInt())
                .limitPrice(in.getLong())
                .side(in.getInt())
                .quantity(in.getLong())
                .accountId(in.getInt())
                .firmId(in.getInt())
                .sessionId(in.getInt())
                .state(in.getInt())
                .entryNanos(in.getLong())
                .displayQty(in.getLong())
                .minQty(in.getLong());
    }

    /// Writes one order state, including an iceberg's pending refill entry.
    ///
    /// @param out the snapshot
    /// @param state the order state
    static void writeState(final SnapshotBuffer out, final OrderState state) {
        out.putLong(state.orderId())
                .putInt(state.sessionId())
                .putInt(state.side())
                .putInt(state.orderType())
                .putLong(state.price())
                .putLong(state.leavesQty())
                .putLong(state.cumQty())
                .putInt(state.status())
                .putInt(state.timeInForce())
                .putInt(state.firmId())
                .putInt(state.accountId())
                .putInt(state.participantId())
                .putLong(state.displayQty())
                .putLong(state.hiddenQty())
                .putBoolean(state.pendingRefill())
                .putInt(state.pegType())
                .putInt(state.pegOffset())
                .putLong(state.pegLimitPrice())
                .putBoolean(state.isDormant())
                .putInt(state.pegIndexSlot())
                .putBoolean(state.aonResting())
                // T-0606 (ADR 064): the ClOrdID and ExecInst flags its fills carry (venue snapshot 6, cluster 10).
                .putInt(state.clOrdIdLength())
                .putInt(state.execInstFlags())
                .putBytes(state.clOrdIdBytes());
        OrderEntry refill = state.pendingRefillEntry();
        out.putBoolean(refill != null);
        if (refill != null) {
            writeEntry(out, refill);
        }
    }

    /// Reads one order state into a claimed `state`.
    ///
    /// @param in the snapshot
    /// @param state the state to fill (reset)
    /// @param pool the book-entry pool, for a pending refill entry
    /// @return `state`
    static OrderState readState(final SnapshotBuffer in, final OrderState state, final OrderEntryPool pool) {
        state.orderId(in.getLong())
                .sessionId(in.getInt())
                .side(in.getInt())
                .orderType(in.getInt())
                .price(in.getLong())
                .leavesQty(in.getLong())
                .cumQty(in.getLong())
                .status(in.getInt())
                .timeInForce(in.getInt())
                .firmId(in.getInt())
                .accountId(in.getInt())
                .participantId(in.getInt())
                .displayQty(in.getLong())
                .hiddenQty(in.getLong())
                .pendingRefill(in.getBoolean())
                .pegType((byte) in.getInt())
                .pegOffset(in.getInt())
                .pegLimitPrice(in.getLong())
                .isDormant(in.getBoolean())
                .pegIndexSlot(in.getInt())
                .aonResting(in.getBoolean());
        int clOrdIdLength = in.getInt();
        int execInstFlags = in.getInt();
        in.getBytes(state.clOrdIdBytes());
        state.identity(clOrdIdLength, execInstFlags);
        if (in.getBoolean()) {
            state.pendingRefillEntry(readEntry(in, pool));
        }
        return state;
    }

    /// Writes a key → order-id-list index, keys ascending, each list in its current order.
    ///
    /// @param out the snapshot
    /// @param index the index
    static void writeIndex(final SnapshotBuffer out, final Int2ObjectHashMap<LongArrayList> index) {
        int[] keys = new int[index.size()];
        int n = 0;
        for (Int2ObjectHashMap<LongArrayList>.KeyIterator it = index.keySet().iterator(); it.hasNext();) {
            int key = it.nextInt();
            if (!index.get(key).isEmpty()) {
                keys[n++] = key;
            }
        }
        Arrays.sort(keys, 0, n);
        out.putInt(n);
        for (int i = 0; i < n; i++) {
            LongArrayList ids = index.get(keys[i]);
            out.putInt(keys[i]).putInt(ids.size());
            for (int j = 0; j < ids.size(); j++) {
                out.putLong(ids.getLong(j));
            }
        }
    }

    /// Reads an index written by [#writeIndex] into an empty `index`.
    ///
    /// @param in the snapshot
    /// @param index the index to fill
    static void readIndex(final SnapshotBuffer in, final Int2ObjectHashMap<LongArrayList> index) {
        int keys = in.getInt();
        for (int i = 0; i < keys; i++) {
            int key = in.getInt();
            int size = in.getInt();
            LongArrayList ids = new LongArrayList();
            for (int j = 0; j < size; j++) {
                ids.addLong(in.getLong());
            }
            index.put(key, ids);
        }
    }
}
