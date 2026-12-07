/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

/// T-0599 (ADR 062, section 1): one source's day-end records, kept in memory in the order read, and the rules
/// that find a date's records from them.
///
/// A day-end record ends a range of dates `(from, to]`, or its own date `to` alone when `from` is 0:
///
/// - a shard's `DAY_CLOSED` that closed carries its range ([#addClose]);
/// - an RFQ marker of date `Y` ends the dates after the highest date of any marker before it, up to `Y`; the
///   source's first marker ends `Y` alone, and a marker not above every earlier one ends nothing ([#addMarker]).
///
/// A source's ranges follow one another without overlap, so at most one record ends a date. The index is made
/// from the source at every start and is never saved: one record a business day.
///
/// Thread safety: thread-safe.
public class DayEndIndex implements DayEnds {

    /// How far back the trading day before a date is looked for.
    private static final int MAX_DAYS_BACK = 366;

    private final BusinessCalendar calendar;
    /// `{position, from, to}`, in the order read.
    private final List<long[]> records = new ArrayList<>();
    /// The highest date of any record kept.
    private long highest;
    /// The position of the last record offered.
    private long lastPosition = -1L;

    /// Creates an empty index.
    ///
    /// @param calendarArg the venue's business days (the trading day before a date, a range's first date)
    public DayEndIndex(final BusinessCalendar calendarArg) {
        this.calendar = calendarArg;
    }

    /// Keeps a shard's close: it ends the dates after `from` up to `to`, or `to` alone when `from` is 0.
    ///
    /// @param position the record's position
    /// @param from the shard's date before the close (`yyyymmdd`), or 0 for its first close
    /// @param to the date it closed (`yyyymmdd`)
    /// @return whether it was kept: not read already, and a range
    public synchronized boolean addClose(final long position, final long from, final long to) {
        if (position <= lastPosition) {
            return false; // read already
        }
        lastPosition = position;
        if (to <= 0L || (from != 0L && to <= from)) {
            return false;
        }
        records.add(new long[] {position, from, to});
        highest = Math.max(highest, to);
        return true;
    }

    /// Keeps an RFQ marker: it ends the dates after the highest of the markers before it, up to its own date; the
    /// first marker ends its own date alone; one not above every earlier marker ends nothing.
    ///
    /// @param position the record's position
    /// @param date the marker's date (`yyyymmdd`)
    public synchronized void addMarker(final long position, final long date) {
        if (position <= lastPosition) {
            return;
        }
        lastPosition = position;
        if (date <= highest) {
            return; // a re-run's, a probe's: it ends nothing new
        }
        records.add(new long[] {position, highest, date});
        highest = date;
    }

    /// The position of the last record offered, kept or not.
    ///
    /// @return the position, or -1 if none was offered
    public synchronized long lastPosition() {
        return lastPosition;
    }

    /// Forgets every record. For the reset between system tests, with the source's records.
    public synchronized void reset() {
        records.clear();
        highest = 0L;
        lastPosition = -1L;
    }

    @Override
    public synchronized long end(final LocalDate date) {
        long day = toNumber(date);
        for (final long[] record : records) {
            if (covers(record[1], record[2], day)) {
                return record[0];
            }
        }
        return -1L;
    }

    @Override
    public synchronized long start(final LocalDate date, final LocalDate firstSettled,
            final @Nullable LocalDate latestFiled) {
        LocalDate before = previousBusinessDay(date);
        if (before == null || before.isBefore(firstSettled)) {
            before = latestFiled; // a day never settled bounds nothing (design review, round 3)
        }
        return before == null ? 0L : Math.max(0L, end(before));
    }

    /// This index holds every record offered; a source that reads more waits in its own [#awaitEnd].
    @Override
    public long awaitEnd(final LocalDate date, final Duration timeout) {
        return end(date);
    }

    @Override
    public synchronized NavigableMap<LocalDate, Long> firstDates() {
        NavigableMap<LocalDate, Long> firsts = new TreeMap<>();
        for (final long[] record : records) {
            firsts.putIfAbsent(firstDate(record[1], record[2]), record[0]);
        }
        return firsts;
    }

    /// The trading day before `date`, or `null` if there is none within a year.
    ///
    /// @param date the date
    /// @return the trading day before it
    public @Nullable LocalDate previousBusinessDay(final LocalDate date) {
        LocalDate day = date.minusDays(1);
        for (int i = 0; i < MAX_DAYS_BACK; i++) {
            if (calendar.isBusinessDay(day)) {
                return day;
            }
            day = day.minusDays(1);
        }
        return null;
    }

    /// A range's first date: its first business day, or its last date if it holds none.
    private LocalDate firstDate(final long from, final long to) {
        LocalDate last = toDate(to);
        if (from == 0L) {
            return last;
        }
        LocalDate day = toDate(from).plusDays(1);
        while (day.isBefore(last) && !calendar.isBusinessDay(day)) {
            day = day.plusDays(1);
        }
        return day;
    }

    /// Whether a range `(from, to]` (from 0: `to` alone) ends `date`.
    ///
    /// @param from the date before the range, or 0
    /// @param to the range's last date
    /// @param date the date
    /// @return `true` if it ends the date
    public static boolean covers(final long from, final long to, final long date) {
        return from == 0L ? date == to : from < date && date <= to;
    }

    /// A date as `yyyymmdd`.
    ///
    /// @param date the date
    /// @return the number
    public static long toNumber(final LocalDate date) {
        return date.getYear() * 10_000L + date.getMonthValue() * 100L + date.getDayOfMonth();
    }

    private static LocalDate toDate(final long yyyymmdd) {
        return LocalDate.of((int) (yyyymmdd / 10_000L), (int) (yyyymmdd / 100L % 100L), (int) (yyyymmdd % 100L));
    }
}
