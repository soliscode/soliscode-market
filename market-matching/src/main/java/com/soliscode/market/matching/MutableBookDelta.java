/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import org.agrona.BufferUtil;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.api.UpdateAction;

/// Mutable `BookDelta` implementation backed by an Agrona `UnsafeBuffer`.
///
/// The matching thread populates a claimed instance via `reset`, `setInstrumentId`,
/// `setSequenceNumber`, and `appendEntry`, then enqueues it to the market-data
/// consumer. The consumer reads the fields via the `BookDelta` interface and
/// returns the instance to the pool. This round-trip keeps the hot path
/// allocation-free.
///
/// Buffer layout (aligned to 8 bytes to avoid split reads on the matching thread):
/// ```
/// [ 0 .. 3 ]  typeByte(1) + pad(3)        // type prefix 0x06 (DELTA)
/// [ 8 ..15 ]  sequenceNumber(8)
/// [16 ..19 ]  instrumentId(4)
/// [20 .. ]    entryCount(1) + pad(3)
/// [24 .. ]    per-entry array (20 bytes without ORDER_COUNT, 28 bytes with)
/// ```
///
/// Per-entry layout:
/// ```
/// [ 0 .. 0 ]  side(1)           // 0=Buy, 1=Sell
/// [ 1 .. 1 ]  updateAction(1)   // 0=ADD, 1=MODIFY, 2=DELETE
/// [ 2 .. 3 ]  pad(2)
/// [ 4 .. 11]  price(8)          // fixed-point x 10,000
/// [12 .. 19]  quantity(8)       // aggregate qty after op; 0 on DELETE
/// [20 .. 23]  orderCount(4)     // ORDER_COUNT only
/// [24 .. 27]  pad(4)            // ORDER_COUNT only
/// ```
///
/// Thread safety: NOT thread-safe. Written by matching thread; read by market-data
/// thread after queue handoff.
public final class MutableBookDelta implements BookDelta {

    /// Type prefix byte identifying this buffer as a `BookDelta` event on the
    /// unified off-critical-path queue. Distinct from `BookChanged` (`0x02`).
    public static final byte TYPE_BYTE = (byte) 0x06;

    private static final int HEADER_BYTES      = 24;
    private static final int ENTRY_BYTES_NO_OC = 20;
    private static final int ENTRY_BYTES_OC    = 28;

    private static final int OFFSET_TYPE           = 0;
    private static final int OFFSET_SEQUENCE       = 8;
    private static final int OFFSET_INSTRUMENT_ID  = 16;
    private static final int OFFSET_ENTRY_COUNT    = 20;

    private static final int ENTRY_OFFSET_SIDE          = 0;
    private static final int ENTRY_OFFSET_UPDATE_ACTION = 1;
    private static final int ENTRY_OFFSET_PRICE         = 4;
    private static final int ENTRY_OFFSET_QUANTITY      = 12;
    private static final int ENTRY_OFFSET_ORDER_COUNT   = 20;

    private final UnsafeBuffer buffer;
    private final int maxEntries;
    private final boolean orderCountEnabled;
    private final int entryStride;

    /// Creates a delta buffer sized for `maxEntries` entries.
    ///
    /// @param maxEntriesArg maximum number of per-level entries this buffer can hold
    /// @param orderCountEnabledArg when true, reserves space for `NumberOfOrders` per entry
    public MutableBookDelta(final int maxEntriesArg, final boolean orderCountEnabledArg) {
        if (maxEntriesArg <= 0) {
            throw new IllegalArgumentException(
                    "maxEntries must be positive: " + maxEntriesArg);
        }
        this.maxEntries = maxEntriesArg;
        this.orderCountEnabled = orderCountEnabledArg;
        this.entryStride = orderCountEnabledArg ? ENTRY_BYTES_OC : ENTRY_BYTES_NO_OC;
        int capacity = HEADER_BYTES + maxEntriesArg * entryStride;
        this.buffer = new UnsafeBuffer(
                BufferUtil.allocateDirectAligned(capacity, 8));
        this.buffer.putByte(OFFSET_TYPE, TYPE_BYTE);
    }

    /// Clears entry count. Preserves instrument id and sequence fields; callers
    /// should overwrite them before appending entries.
    public void reset() {
        buffer.putByte(OFFSET_ENTRY_COUNT, (byte) 0);
    }

    /// Sets the per-instrument monotonic sequence number.
    ///
    /// @param seq the sequence value
    public void setSequenceNumber(final long seq) {
        buffer.putLong(OFFSET_SEQUENCE, seq);
    }

    /// Sets the instrument identifier.
    ///
    /// @param instrumentId the instrument id
    public void setInstrumentId(final int instrumentId) {
        buffer.putInt(OFFSET_INSTRUMENT_ID, instrumentId);
    }

    /// Appends one per-level entry.
    ///
    /// @param side 0 for Buy (bid), 1 for Sell (ask)
    /// @param action the update action
    /// @param price price fixed-point × 10,000
    /// @param quantity aggregate quantity after the change (0 on DELETE)
    /// @param orderCount order count after the change (ignored when ORDER_COUNT disabled)
    /// @return the index of the appended entry
    /// @throws IllegalStateException if the buffer is full
    public int appendEntry(final int side, final UpdateAction action, final long price,
                           final long quantity, final int orderCount) {
        int count = buffer.getByte(OFFSET_ENTRY_COUNT) & 0xFF;
        if (count >= maxEntries) {
            throw new IllegalStateException(
                    "MutableBookDelta full: maxEntries=" + maxEntries);
        }
        int base = HEADER_BYTES + count * entryStride;
        buffer.putByte(base + ENTRY_OFFSET_SIDE, (byte) side);
        buffer.putByte(base + ENTRY_OFFSET_UPDATE_ACTION,
                (byte) action.fixWireValue());
        buffer.putLong(base + ENTRY_OFFSET_PRICE, price);
        buffer.putLong(base + ENTRY_OFFSET_QUANTITY, quantity);
        if (orderCountEnabled) {
            buffer.putInt(base + ENTRY_OFFSET_ORDER_COUNT, orderCount);
        }
        buffer.putByte(OFFSET_ENTRY_COUNT, (byte) (count + 1));
        return count;
    }

    /// Maximum number of entries this buffer can hold.
    ///
    /// @return the configured capacity
    public int maxEntries() {
        return maxEntries;
    }

    /// Whether ORDER_COUNT is encoded per entry.
    ///
    /// @return true if the buffer reserves space for NumberOfOrders
    public boolean orderCountEnabled() {
        return orderCountEnabled;
    }

    /// Backing `UnsafeBuffer` for SBE encoding paths (Topology B/C).
    ///
    /// @return the underlying buffer
    public UnsafeBuffer buffer() {
        return buffer;
    }

    // ---- BookDelta interface ----

    @Override
    public long sequenceNumber() {
        return buffer.getLong(OFFSET_SEQUENCE);
    }

    @Override
    public int instrumentId() {
        return buffer.getInt(OFFSET_INSTRUMENT_ID);
    }

    @Override
    public int entryCount() {
        return buffer.getByte(OFFSET_ENTRY_COUNT) & 0xFF;
    }

    @Override
    public int side(final int entry) {
        checkIndex(entry);
        return buffer.getByte(entryBase(entry) + ENTRY_OFFSET_SIDE) & 0xFF;
    }

    @Override
    public long price(final int entry) {
        checkIndex(entry);
        return buffer.getLong(entryBase(entry) + ENTRY_OFFSET_PRICE);
    }

    @Override
    public long quantity(final int entry) {
        checkIndex(entry);
        return buffer.getLong(entryBase(entry) + ENTRY_OFFSET_QUANTITY);
    }

    @Override
    public int updateAction(final int entry) {
        checkIndex(entry);
        return buffer.getByte(entryBase(entry) + ENTRY_OFFSET_UPDATE_ACTION) & 0xFF;
    }

    @Override
    public int orderCount(final int entry) {
        checkIndex(entry);
        if (!orderCountEnabled) {
            return 0;
        }
        return buffer.getInt(entryBase(entry) + ENTRY_OFFSET_ORDER_COUNT);
    }

    private int entryBase(final int entry) {
        return HEADER_BYTES + entry * entryStride;
    }

    private void checkIndex(final int entry) {
        int count = entryCount();
        if (entry < 0 || entry >= count) {
            throw new IndexOutOfBoundsException(
                    "entry index " + entry + " out of range [0," + count + ")");
        }
    }
}
