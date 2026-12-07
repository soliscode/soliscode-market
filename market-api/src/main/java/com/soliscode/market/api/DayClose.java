/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.LocalDate;

/// T-0523 (ADR 061, section 2): the outcomes of a [CommandType#CLOSE_DAY] and the reading of the
/// [EventType#DAY_CLOSED] that answers it.
///
/// Dates are `yyyymmdd` as a number, 0 for none.
public final class DayClose {

    /// The shard had closed the date already: nothing changed.
    public static final int ALREADY = 0;
    /// The shard closed every date up to the command's that it had not closed, and cancelled its Day
    /// orders.
    public static final int CLOSED = 1;
    /// A start on a shard that had never closed a date: the date is its starting point; nothing was
    /// cancelled.
    public static final int STARTED = 2;
    /// The shard had the date already, and its date is only a starting point (no close since its
    /// start): nothing changed.
    public static final int ALREADY_AT_START = 3;

    private DayClose() {
    }

    /// Whether an outcome ends a day for a reader (volumes, report tails, settlement, the daily
    /// sequence reset): only a close does. A start only marks where settlement starts, and an
    /// already changes nothing.
    ///
    /// @param outcome the record's `execType`
    /// @return `true` for [#CLOSED]
    public static boolean endsDay(final int outcome) {
        return outcome == CLOSED;
    }

    /// Whether an outcome changed nothing in the shard ([#ALREADY] or [#ALREADY_AT_START]).
    ///
    /// @param outcome the record's `execType`
    /// @return `true` if the shard had the date already
    public static boolean isAlready(final int outcome) {
        return outcome == ALREADY || outcome == ALREADY_AT_START;
    }

    /// A business date as the commands and records carry it.
    ///
    /// @param date the date
    /// @return `yyyymmdd`
    public static long toNumber(final LocalDate date) {
        return date.getYear() * 10_000L + date.getMonthValue() * 100L + date.getDayOfMonth();
    }

    /// A business date from its number.
    ///
    /// @param yyyymmdd the number, not 0
    /// @return the date
    public static LocalDate toDate(final long yyyymmdd) {
        return LocalDate.of((int) (yyyymmdd / 10_000L), (int) (yyyymmdd / 100L % 100L), (int) (yyyymmdd % 100L));
    }
}
