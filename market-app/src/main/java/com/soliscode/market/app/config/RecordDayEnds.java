/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Duration;
import java.time.LocalDate;
import java.util.NavigableMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.eod.BusinessCalendar;
import com.soliscode.market.eod.DayEndIndex;
import com.soliscode.market.eod.DayEnds;

/// T-0599 (ADR 062, section 1): the day ends of one settlement source ([SettlementRecords]), indexed in memory as
/// its records are read, from its first record at each start, and never saved.
///
/// Its cut records are a shard's `DAY_CLOSED` that closed (Topologies A, B and C: [SettlementRecordReader#CUT],
/// its range in its quantity and price) or an RFQ marker ([SettlementRecordReader#ANY_EARLIER] in its quantity),
/// each made a range by [DayEndIndex].
///
/// Thread safety: thread-safe.
final class RecordDayEnds implements DayEnds {

    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    private final SettlementRecords records;
    private final DayEndIndex index;
    /// The position of the last record read.
    private long scanned;

    /// Creates the day ends of a source.
    ///
    /// @param recordsArg the source's records
    /// @param calendar the venue's business days
    RecordDayEnds(final SettlementRecords recordsArg, final BusinessCalendar calendar) {
        this.records = recordsArg;
        this.index = new DayEndIndex(calendar);
    }

    /// Reads the records that came since the last read, keeping their day-end records.
    private synchronized void refresh() {
        try (SettlementRecordReader reader = records.openAfter(scanned)) {
            while (reader.next()) {
                scanned = reader.position();
                if (reader.kind() != SettlementRecordReader.CUT) {
                    continue;
                }
                if (reader.quantity() == SettlementRecordReader.ANY_EARLIER) {
                    index.addMarker(reader.position(), reader.price());
                } else {
                    index.addClose(reader.position(), reader.quantity(), reader.price());
                }
            }
        }
    }

    /// Forgets every day-end record: the test reset leaves out every record held now ([SettlementRecords#reset]).
    synchronized void reset() {
        index.reset();
        scanned = records.lastPosition();
    }

    @Override
    public long end(final LocalDate date) {
        refresh();
        return index.end(date);
    }

    @Override
    public long start(final LocalDate date, final LocalDate firstSettled, final @Nullable LocalDate latestFiled) {
        refresh();
        return index.start(date, firstSettled, latestFiled);
    }

    @Override
    public long awaitEnd(final LocalDate date, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            long end = end(date);
            if (end >= 0L || System.nanoTime() - deadline >= 0) {
                return end;
            }
            LockSupport.parkNanos(POLL_NANOS);
        }
    }

    @Override
    public NavigableMap<LocalDate, Long> firstDates() {
        refresh();
        return index.firstDates();
    }
}
