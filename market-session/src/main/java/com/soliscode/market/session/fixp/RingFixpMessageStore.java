/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.lang.invoke.VarHandle;

import org.agrona.BitUtil;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.session.OrderEntrySink;

/// A [FixpMessageStore] over three buffers, the same layout in memory and in a mapped file:
///
/// - a **header** of [#HEADER_LENGTH] bytes: the geometry, the FIXP session id, the next number,
///   the first retained, the highest written, the evicted-unsent count and the journal position per
///   shard;
/// - an **index**, one `long` per slot: the logical offset of the message whose number maps to it
///   (`seqNo % indexCapacity`);
/// - the **data**, a ring of records (`int` length, whose sign bit says whether a connection has
///   written the message, `int` shard, `long` journal position, the
///   message, padded to 8 bytes), addressed by a logical offset that only grows. A record never
///   wraps: one that would is placed at the ring's start instead.
///
/// An append writes the record and its index slot, then publishes the next number (an ordered
/// write, then a store-store fence, so that no later write lands before it), then raises its
/// shard's position. Eviction raises the first retained number, then fences, before the new record
/// overwrites the evicted ones. A process that stops between the publish and the raise leaves a
/// position behind the last record; opening the store again raises it from that record
/// ([#reconcile]).
///
/// After [#close] the buffers are detached (empty), so a call on a closed store throws
/// `IndexOutOfBoundsException` rather than reading memory a mapped store has given back.
///
/// Thread safety: none (see [FixpMessageStore]).
public abstract sealed class RingFixpMessageStore implements FixpMessageStore
        permits InMemoryFixpMessageStore, MappedFixpMessageStore {

    /// The header's length.
    public static final int HEADER_LENGTH = 4096;

    /// The most shards a store keeps a position for.
    public static final int MAX_SHARDS = 502;

    /// The most messages a store keeps (its index, one `long` each, is one buffer).
    public static final long MAX_INDEX_CAPACITY = (Integer.MAX_VALUE - BitUtil.SIZE_OF_LONG) / BitUtil.SIZE_OF_LONG;

    /// The most bytes a store keeps (its data is one buffer).
    public static final long MAX_DATA_CAPACITY = Integer.MAX_VALUE - BitUtil.SIZE_OF_LONG;

    /// The fewest bytes a store keeps: a frame of the longest size FIXP takes, with its record header.
    public static final long MIN_DATA_CAPACITY = 2 * 65_536;

    /// The header of each record in the data ring: its length, shard and journal position.
    static final int RECORD_HEADER_LENGTH = 16;

    static final int MAGIC = 0x46_58_50_53; // "FXPS"
    static final int VERSION = 1;
    static final int MAGIC_OFFSET = 0;
    static final int VERSION_OFFSET = 4;
    static final int INDEX_CAPACITY_OFFSET = 8;
    static final int DATA_CAPACITY_OFFSET = 16;
    static final int SESSION_ID_HIGH_OFFSET = 24;
    static final int SESSION_ID_LOW_OFFSET = 32;
    static final int NEXT_SEQ_NO_OFFSET = 40;
    static final int FIRST_RETAINED_OFFSET = 48;
    static final int HIGHEST_WRITTEN_OFFSET = 56;
    static final int EVICTED_UNSENT_OFFSET = 64;
    static final int SHARD_COUNT_OFFSET = 72;
    static final int POSITIONS_OFFSET = 80;

    private static final int RECORD_ALIGNMENT = BitUtil.SIZE_OF_LONG;
    private static final int SHARD_IN_RECORD = 4;
    private static final int POSITION_IN_RECORD = 8;
    /// A record's length carries, in its sign bit, whether a connection has written it (T-0442).
    private static final int WRITTEN_FLAG = 0x8000_0000;
    private static final int LENGTH_MASK = 0x7FFF_FFFF;

    private final String label;
    private final FixpEvictionListener evictionListener;
    private final UnsafeBuffer header;
    private final UnsafeBuffer index;
    private final UnsafeBuffer data;
    private final long indexCapacity;
    private final long dataCapacity;
    private final int shardCount;
    private long tail;

    /// Creates the store over buffers whose header is set ([#format] for a new one).
    ///
    /// @param labelArg the configured session's name, for the log
    /// @param evictionListenerArg told of each message evicted unwritten
    /// @param headerArg the header
    /// @param indexArg the index
    /// @param dataArg the data ring
    RingFixpMessageStore(final String labelArg, final FixpEvictionListener evictionListenerArg,
            final UnsafeBuffer headerArg, final UnsafeBuffer indexArg, final UnsafeBuffer dataArg) {
        this.label = labelArg;
        this.evictionListener = evictionListenerArg;
        this.header = headerArg;
        this.index = indexArg;
        this.data = dataArg;
        this.indexCapacity = headerArg.getLong(INDEX_CAPACITY_OFFSET);
        this.dataCapacity = headerArg.getLong(DATA_CAPACITY_OFFSET);
        this.shardCount = headerArg.getInt(SHARD_COUNT_OFFSET);
        reconcile();
    }

    /// Sets a new store's header.
    ///
    /// @param header the header
    /// @param geometry the store's geometry
    /// @param sessionIdHigh the FIXP session id's high 64 bits
    /// @param sessionIdLow the FIXP session id's low 64 bits
    static void format(final MutableDirectBuffer header, final Geometry geometry, final long sessionIdHigh,
            final long sessionIdLow) {
        header.setMemory(0, HEADER_LENGTH, (byte) 0);
        header.putInt(VERSION_OFFSET, VERSION);
        header.putLong(INDEX_CAPACITY_OFFSET, geometry.indexCapacity());
        header.putLong(DATA_CAPACITY_OFFSET, geometry.dataCapacity());
        header.putLong(SESSION_ID_HIGH_OFFSET, sessionIdHigh);
        header.putLong(SESSION_ID_LOW_OFFSET, sessionIdLow);
        header.putLong(NEXT_SEQ_NO_OFFSET, 1L);
        header.putLong(FIRST_RETAINED_OFFSET, 1L);
        header.putInt(SHARD_COUNT_OFFSET, geometry.shardCount());
        for (int shard = 0; shard < geometry.shardCount(); shard++) {
            header.putLong(positionOffset(shard), OrderEntrySink.NO_POSITION);
        }
        header.putInt(MAGIC_OFFSET, MAGIC);
    }

    /// Returns the FIXP session id's high 64 bits.
    ///
    /// @return the bits
    public long sessionIdHigh() {
        return header.getLong(SESSION_ID_HIGH_OFFSET);
    }

    /// Returns the FIXP session id's low 64 bits.
    ///
    /// @return the bits
    public long sessionIdLow() {
        return header.getLong(SESSION_ID_LOW_OFFSET);
    }

    @Override
    public long nextSeqNo() {
        return header.getLongVolatile(NEXT_SEQ_NO_OFFSET);
    }

    @Override
    public long firstRetained() {
        return header.getLong(FIRST_RETAINED_OFFSET);
    }

    @Override
    public long highestWritten() {
        return header.getLong(HIGHEST_WRITTEN_OFFSET);
    }

    @Override
    public void markWritten(final long seqNo) {
        requireAppended(seqNo);
        for (long n = Math.max(highestWritten() + 1, firstRetained()); n <= seqNo; n++) {
            flagWritten(n);
        }
        if (seqNo > highestWritten()) {
            header.putLong(HIGHEST_WRITTEN_OFFSET, seqNo);
        }
    }

    @Override
    public void markMessageWritten(final long seqNo) {
        requireAppended(seqNo);
        if (!retained(seqNo)) {
            return;
        }
        flagWritten(seqNo);
        long written = Math.max(highestWritten(), firstRetained() - 1);
        long next = nextSeqNo();
        while (written + 1 < next && isFlagged(written + 1)) {
            written++;
        }
        if (written > highestWritten()) {
            header.putLong(HIGHEST_WRITTEN_OFFSET, written);
        }
    }

    @Override
    public boolean isWritten(final long seqNo) {
        return retained(seqNo) ? isFlagged(seqNo) : seqNo <= highestWritten();
    }

    private void requireAppended(final long seqNo) {
        if (seqNo >= nextSeqNo()) {
            throw new IllegalArgumentException("FIXP " + label + ": message " + seqNo + " not stored, the next is "
                    + nextSeqNo());
        }
    }

    private void flagWritten(final long seqNo) {
        int at = recordAt(seqNo);
        data.putInt(at, data.getInt(at) | WRITTEN_FLAG);
    }

    private boolean isFlagged(final long seqNo) {
        return (data.getInt(recordAt(seqNo)) & WRITTEN_FLAG) != 0;
    }

    @Override
    public long append(final DirectBuffer buffer, final int offset, final int length, final int shard,
            final long journalPosition) {
        long recordLength = recordLength(length);
        if (recordLength > dataCapacity) {
            throw new IllegalArgumentException("FIXP " + label + ": a message of " + length
                    + " bytes is longer than the store's " + dataCapacity);
        }
        if (shard != OrderEntrySink.NO_SHARD && (shard < 0 || shard >= shardCount)) {
            throw new IllegalArgumentException("FIXP " + label + ": shard " + shard + " is not one of the store's "
                    + shardCount);
        }
        long seqNo = nextSeqNo();
        long start = placement(recordLength);
        makeRoom(start + recordLength);
        int at = (int) (start % dataCapacity);
        data.putInt(at, length);
        data.putInt(at + SHARD_IN_RECORD, shard);
        data.putLong(at + POSITION_IN_RECORD, journalPosition);
        data.putBytes(at + RECORD_HEADER_LENGTH, buffer, offset, length);
        index.putLong(slot(seqNo), start);
        tail = start + recordLength;
        header.putLongOrdered(NEXT_SEQ_NO_OFFSET, seqNo + 1);
        VarHandle.storeStoreFence();
        raisePosition(shard, journalPosition);
        return seqNo;
    }

    @Override
    public int length(final long seqNo) {
        if (!retained(seqNo)) {
            return NOT_RETAINED;
        }
        return data.getInt(recordAt(seqNo)) & LENGTH_MASK;
    }

    @Override
    public int read(final long seqNo, final MutableDirectBuffer destination, final int offset) {
        if (!retained(seqNo)) {
            return NOT_RETAINED;
        }
        int at = recordAt(seqNo);
        int length = data.getInt(at) & LENGTH_MASK;
        destination.putBytes(offset, data, at + RECORD_HEADER_LENGTH, length);
        return length;
    }

    @Override
    public int shardOf(final long seqNo) {
        return data.getInt(recordAt(requireRetained(seqNo)) + SHARD_IN_RECORD);
    }

    @Override
    public long journalPositionOf(final long seqNo) {
        return data.getLong(recordAt(requireRetained(seqNo)) + POSITION_IN_RECORD);
    }

    @Override
    public long journalPosition(final int shard) {
        if (shard < 0 || shard >= shardCount) {
            throw new IllegalArgumentException("FIXP " + label + ": shard " + shard + " is not one of the store's "
                    + shardCount);
        }
        return header.getLong(positionOffset(shard));
    }

    @Override
    public boolean holds(final int shard, final long journalPosition) {
        return shard != OrderEntrySink.NO_SHARD && journalPosition <= journalPosition(shard);
    }

    @Override
    public int shardCount() {
        return shardCount;
    }

    @Override
    public long evictedUnsent() {
        return header.getLong(EVICTED_UNSENT_OFFSET);
    }

    @Override
    public void cutWritten() {
        long through = Math.min(highestWritten(), nextSeqNo() - 1);
        if (through >= firstRetained()) {
            header.putLong(FIRST_RETAINED_OFFSET, through + 1);
        }
    }

    @Override
    public long indexCapacity() {
        return indexCapacity;
    }

    @Override
    public long dataCapacity() {
        return dataCapacity;
    }

    /// Detaches the buffers, so that a later call throws rather than reads them. A mapped store
    /// calls it before it unmaps.
    final void detach() {
        for (final UnsafeBuffer buffer : new UnsafeBuffer[] {header, index, data}) {
            buffer.wrap(new byte[0]);
        }
    }

    /// Returns the configured session's name the store logs under.
    ///
    /// @return the name
    String label() {
        return label;
    }

    private void reconcile() {
        long last = nextSeqNo() - 1;
        if (last < firstRetained()) {
            tail = 0L;
            return;
        }
        long start = index.getLong(slot(last));
        int at = (int) (start % dataCapacity);
        tail = start + recordLength(data.getInt(at) & LENGTH_MASK);
        raisePosition(data.getInt(at + SHARD_IN_RECORD), data.getLong(at + POSITION_IN_RECORD));
    }

    @Override
    public void raiseJournalPosition(final int shard, final long journalPosition) {
        if (shard < 0 || shard >= shardCount()) {
            throw new IllegalArgumentException("FIXP store has no shard " + shard);
        }
        raisePosition(shard, journalPosition);
    }

    private void raisePosition(final int shard, final long journalPosition) {
        if (shard != OrderEntrySink.NO_SHARD && journalPosition > header.getLong(positionOffset(shard))) {
            header.putLong(positionOffset(shard), journalPosition);
        }
    }

    private long placement(final long recordLength) {
        long room = dataCapacity - tail % dataCapacity;
        return room < recordLength ? tail + room : tail;
    }

    private void makeRoom(final long end) {
        long retained = firstRetained();
        long first = retained;
        long next = nextSeqNo();
        while (first < next && (next - first >= indexCapacity || end - index.getLong(slot(first)) > dataCapacity)) {
            evict(first);
            first++;
        }
        if (first != retained) {
            // The evicted records are overwritten next: the raised first number must land before them.
            header.putLong(FIRST_RETAINED_OFFSET, first);
            VarHandle.storeStoreFence();
        }
    }

    private void evict(final long seqNo) {
        if (!isFlagged(seqNo)) {
            header.putLong(EVICTED_UNSENT_OFFSET, evictedUnsent() + 1);
            int at = recordAt(seqNo);
            evictionListener.evictedUnsent(label, seqNo, data, at + RECORD_HEADER_LENGTH,
                    data.getInt(at) & LENGTH_MASK);
        }
    }

    private boolean retained(final long seqNo) {
        return seqNo >= firstRetained() && seqNo < nextSeqNo();
    }

    private long requireRetained(final long seqNo) {
        if (!retained(seqNo)) {
            throw new IllegalArgumentException("FIXP " + label + ": message " + seqNo + " not retained");
        }
        return seqNo;
    }

    private int recordAt(final long seqNo) {
        return (int) (index.getLong(slot(seqNo)) % dataCapacity);
    }

    private int slot(final long seqNo) {
        return (int) (seqNo % indexCapacity) * BitUtil.SIZE_OF_LONG;
    }

    private static long recordLength(final int length) {
        return BitUtil.align((long) RECORD_HEADER_LENGTH + length, RECORD_ALIGNMENT);
    }

    private static int positionOffset(final int shard) {
        return POSITIONS_OFFSET + shard * BitUtil.SIZE_OF_LONG;
    }

    /// A store's size: its index capacity (messages), data capacity (bytes) and shard count.
    ///
    /// @param indexCapacity the most messages kept
    /// @param dataCapacity the most bytes kept, a multiple of 8
    /// @param shardCount the journal shards a position is kept for
    public record Geometry(long indexCapacity, long dataCapacity, int shardCount) {

        /// Checks the geometry.
        ///
        /// @param indexCapacity the most messages kept, from 1 to [#MAX_INDEX_CAPACITY]
        /// @param dataCapacity the most bytes kept, a multiple of 8 from [#MIN_DATA_CAPACITY] to
        ///     [#MAX_DATA_CAPACITY]
        /// @param shardCount the journal shards a position is kept for, from 1 to [#MAX_SHARDS]
        public Geometry {
            if (indexCapacity < 1 || indexCapacity > MAX_INDEX_CAPACITY) {
                throw new IllegalArgumentException("FIXP store message capacity " + indexCapacity
                        + " is not between 1 and " + MAX_INDEX_CAPACITY);
            }
            if (dataCapacity < MIN_DATA_CAPACITY || dataCapacity > MAX_DATA_CAPACITY
                    || dataCapacity % RECORD_ALIGNMENT != 0) {
                throw new IllegalArgumentException("FIXP store byte capacity " + dataCapacity
                        + " is not a multiple of 8 between " + MIN_DATA_CAPACITY + " and " + MAX_DATA_CAPACITY);
            }
            if (shardCount < 1 || shardCount > MAX_SHARDS) {
                throw new IllegalArgumentException("FIXP store shard count " + shardCount + " is not between 1 and "
                        + MAX_SHARDS);
            }
        }

        /// Returns the geometry for a retention: at most `maxMessages` and `maxBytes` (rounded down to
        /// a multiple of 8), and no more messages than the bytes can hold at their smallest, a record
        /// of an empty SBE message.
        ///
        /// @param maxMessages the retention's message count
        /// @param maxBytes the retention's bytes
        /// @param shardCount the journal shards
        /// @return the geometry
        public static Geometry of(final long maxMessages, final long maxBytes, final int shardCount) {
            long bytes = maxBytes - maxBytes % RECORD_ALIGNMENT;
            long smallest = recordLength(Sofh.MIN_FRAME_LENGTH - Sofh.HEADER_LENGTH);
            return new Geometry(Math.min(maxMessages, Math.max(1L, bytes / smallest)), bytes, shardCount);
        }
    }
}
