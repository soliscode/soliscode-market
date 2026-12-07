/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Map;
import java.util.NavigableMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.cluster.ClusterProtocol;
import com.soliscode.market.cluster.OutputRecordingScan.Place;
import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.DayEndIndex;
import com.soliscode.market.eod.DayEnds;
import com.soliscode.market.transport.codec.sbe.SbeCodec;

/// T-0599 (ADR 062, section 2): one matching shard's settlement records on a matching cluster, read from a member's
/// recording of the shard's output ([com.soliscode.market.aggregation.OutputFollower]) from its first record.
///
/// A record's position is its record number in the shard's output. Of each output record only what settlement
/// counts is kept: a fill (its order, fill id, account, instrument and side, which the engine writes into every
/// fill, T-0271; price and quantity: 64 bytes) and a `DAY_CLOSED` that closed, whose range goes into the shard's
/// day-end index ([#dayEnds]), never let go of. Busts and corrections cannot be made on a cluster (T-0537), so none
/// comes.
///
/// **Letting go.** At each day-end record read, the records before the end of the latest settled date whose
/// `CONTINUOUS` fills have all matured are let go of ([#letGoAt]); after each run, what the run says (T-0271). So
/// the records held are the unsettled dates', whether the reader reads history after a start or follows the shard.
///
/// Thread safety: thread-safe. Records are added on the follower's thread and read on the end-of-day thread.
final class ShardSettlementRecords implements SettlementRecords {

    private static final int FIELDS = 9;
    private static final int POSITION = 0;
    private static final int KIND = 1;
    private static final int ORDER_ID = 2;
    private static final int FILL_ID = 3;
    private static final int ACCOUNT = 4;
    private static final int INSTRUMENT = 5;
    private static final int SIDE = 6;
    private static final int PRICE = 7;
    private static final int QUANTITY = 8;
    private static final int INITIAL_RECORDS = 1024;
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private final int shard;
    private final Object lock = new Object();
    private final DayEndIndex index;
    private final SbeCodec codec = new SbeCodec();
    private final ByteBuffer decodeBuffer = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
    private final UnsafeBuffer decodeView = new UnsafeBuffer(decodeBuffer);
    private final Days days = new Days();
    /// What may be let go of when a day-end record of a first date is read: a position, or 0.
    private volatile Function<LocalDate, Long> letGo = date -> 0L;
    /// `FIELDS` longs a record.
    private long[] fields = new long[INITIAL_RECORDS * FIELDS];
    private int count;
    /// The position before which the records are not held: let go of, or before the recording's first.
    private long released;
    /// The position before which the recording held no record (its first record's number less one), 0 if it
    /// started at the log's first record.
    private volatile long firstPosition;
    /// The position of the last record read.
    private volatile long lastRead;
    /// T-0599 (review of the branch): the position at and before which records were let go of (not the recording's
    /// start): [DayEnds#heldFrom].
    private volatile long letGoTo;
    /// Why the shard's records stopped, or `null`.
    private volatile @Nullable String failure;

    /// Creates a shard's records.
    ///
    /// @param shardArg the shard
    /// @param calendar the venue's business days
    ShardSettlementRecords(final int shardArg, final BusinessCalendar calendar) {
        this.shard = shardArg;
        this.index = new DayEndIndex(calendar);
    }

    /// Sets what may be let go of when a day-end record is read (the processor's rule, ADR 062 section 2).
    ///
    /// @param letGoArg from a day-end record's first date, the position before which records may go
    void letGoWith(final Function<LocalDate, Long> letGoArg) {
        this.letGo = letGoArg;
    }

    /// The shard's day ends.
    ///
    /// @return the day ends
    DayEnds dayEnds() {
        return days;
    }

    /// The shard.
    ///
    /// @return its number
    int shard() {
        return shard;
    }

    /// The recording opened at `firstRecordNumber`: no record before it is held.
    ///
    /// @param firstRecordNumber the recording's first record, 0 if it held none
    void startedAt(final long firstRecordNumber) {
        firstPosition = Math.max(0L, firstRecordNumber - 1L);
        synchronized (lock) {
            released = Math.max(released, firstPosition);
        }
    }

    /// The shard's reader stopped.
    ///
    /// @param why the error
    void failed(final String why) {
        failure = why;
    }

    /// Keeps what settlement counts of one output record. Called on the follower's thread.
    ///
    /// @param place the record's identity
    /// @param buffer the record
    /// @param offset where it starts
    /// @param length its length
    void onRecord(final Place place, final DirectBuffer buffer, final int offset, final int length) {
        long position = place.recordNumber();
        lastRead = Math.max(lastRead, position);
        int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
        if (ClusterProtocol.kindOf(kindField) != ClusterProtocol.OUT_EVENT) {
            return;
        }
        if (ClusterProtocol.versionOf(kindField) != ClusterProtocol.FORMAT_VERSION) {
            throw new OutputRecordUnreadableException("record " + position + " of shard " + shard
                    + " is of format version "
                    + ClusterProtocol.versionOf(kindField) + "; this release reads version "
                    + ClusterProtocol.FORMAT_VERSION);
        }
        decodeView.putBytes(0, buffer, offset + ClusterProtocol.OUT_BODY_OFFSET,
                length - ClusterProtocol.OUT_BODY_OFFSET);
        MatchingEvent event = codec.decode(decodeBuffer, 0);
        int kind = SettlementRecordReader.kindOf(event);
        if (kind == SettlementRecordReader.NONE) {
            return;
        }
        if (kind == SettlementRecordReader.CUT) {
            if (index.addClose(position, event.cumulativeQuantity(), event.fillPrice())) {
                Map.Entry<LocalDate, Long> first = index.firstDates().lastEntry();
                if (first != null && first.getValue() == position) {
                    letGoAt(first.getKey());
                }
            }
            return;
        }
        record(position, kind, event);
    }

    /// At a day-end record of `firstDate`: lets go of what the processor's rule allows.
    private void letGoAt(final LocalDate firstDate) {
        long before = letGo.apply(firstDate);
        if (before > 0L) {
            release(before);
        }
    }

    private void record(final long position, final int kind, final MatchingEvent event) {
        synchronized (lock) {
            if (count * FIELDS == fields.length) {
                fields = Arrays.copyOf(fields, fields.length * 2);
            }
            int at = count * FIELDS;
            fields[at + POSITION] = position;
            fields[at + KIND] = kind;
            fields[at + ORDER_ID] = event.orderId();
            fields[at + FILL_ID] = event.fillId();
            fields[at + ACCOUNT] = event.accountId();
            fields[at + INSTRUMENT] = event.instrumentId();
            fields[at + SIDE] = event.side();
            fields[at + PRICE] = event.fillPrice();
            fields[at + QUANTITY] = event.fillQuantity();
            count++;
        }
    }

    /// Lets go of the records at and before `position` (T-0271's release, and [#letGoAt]).
    ///
    /// @param position the position
    void release(final long position) {
        synchronized (lock) {
            letGoTo = Math.max(letGoTo, position);
            if (position <= released) {
                return;
            }
            released = position;
            int drop = 0;
            while (drop < count && fields[drop * FIELDS + POSITION] <= position) {
                drop++;
            }
            if (drop == 0) {
                return;
            }
            int live = count - drop;
            System.arraycopy(fields, drop * FIELDS, fields, 0, live * FIELDS);
            count = live;
            int capacity = fields.length / FIELDS;
            if (capacity > INITIAL_RECORDS && live * 4 < capacity) {
                fields = Arrays.copyOf(fields, Math.max(INITIAL_RECORDS, live * 2) * FIELDS);
            }
        }
    }

    /// Records held.
    ///
    /// @return the count
    int held() {
        synchronized (lock) {
            return count;
        }
    }

    @Override
    public SettlementRecordReader openAfter(final long position) {
        return new Reader(position);
    }

    @Override
    public long lastPosition() {
        return lastRead;
    }

    @Override
    public boolean isDurable() {
        return false;
    }

    @Override
    public void reset() {
        synchronized (lock) {
            count = 0;
            released = lastRead;
            letGoTo = 0L; // the records after the reset start a new set of dates
        }
        index.reset();
    }

    /// The shard's day ends: its index, waited on while the follower reads.
    private final class Days implements DayEnds {

        @Override
        public long end(final LocalDate date) {
            return index.end(date);
        }

        @Override
        public long start(final LocalDate date, final LocalDate firstSettled, final @Nullable LocalDate latestFiled) {
            return index.start(date, firstSettled, latestFiled);
        }

        @Override
        public long awaitEnd(final LocalDate date, final Duration timeout) {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                String stopped = failure;
                if (stopped != null) {
                    throw new IllegalStateException("shard " + shard + "'s output is no longer read: " + stopped);
                }
                long end = index.end(date);
                if (end >= 0L || System.nanoTime() - deadline >= 0) {
                    return end;
                }
                LockSupport.parkNanos(POLL_NANOS);
            }
        }

        @Override
        public NavigableMap<LocalDate, Long> firstDates() {
            return index.firstDates();
        }

        @Override
        public long firstPosition() {
            return firstPosition;
        }

        @Override
        public long heldFrom() {
            return letGoTo;
        }
    }

    /// Reads the records after a position, copying each out under the lock.
    private final class Reader implements SettlementRecordReader {

        private final long[] current = new long[FIELDS];
        private long after;

        Reader(final long afterArg) {
            this.after = afterArg;
        }

        @Override
        public boolean next() {
            synchronized (lock) {
                int at = firstAfter(after);
                if (at >= count) {
                    return false;
                }
                System.arraycopy(fields, at * FIELDS, current, 0, FIELDS);
                after = current[POSITION];
                return true;
            }
        }

        /// The index of the first record held after `position` (the positions ascend).
        private int firstAfter(final long position) {
            int low = 0;
            int high = count;
            while (low < high) {
                int mid = (low + high) >>> 1;
                if (fields[mid * FIELDS + POSITION] <= position) {
                    low = mid + 1;
                } else {
                    high = mid;
                }
            }
            return low;
        }

        @Override public long position() { return current[POSITION]; }
        @Override public int kind() { return (int) current[KIND]; }
        @Override public long orderId() { return current[ORDER_ID]; }
        @Override public long fillId() { return current[FILL_ID]; }
        @Override public int accountId() { return (int) current[ACCOUNT]; }
        @Override public int instrumentId() { return (int) current[INSTRUMENT]; }
        @Override public int side() { return (int) current[SIDE]; }
        @Override public long price() { return current[PRICE]; }
        @Override public long quantity() { return current[QUANTITY]; }

        @Override
        public void close() {
            // nothing held
        }
    }
}
