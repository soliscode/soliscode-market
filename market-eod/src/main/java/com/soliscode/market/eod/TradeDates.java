/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.Map;
import java.util.NavigableMap;

/// Answers "which business date does the event at this position belong to" from the settlement
/// day-end records (T-0246, T-0599): the first date of the first record at or after the position, and the open business
/// date for an event after every cut.
///
/// A fill's trade date is the business date whose end of day closed it out, not a wall-clock
/// reading: the matching events carry no date.
///
/// Thread safety: immutable.
public final class TradeDates {

    private final long[] cutPositions;
    private final LocalDate[] cutDates;
    private final LocalDate openDate;

    private TradeDates(final long[] cutPositionsArg, final LocalDate[] cutDatesArg, final LocalDate openDateArg) {
        this.cutPositions = cutPositionsArg;
        this.cutDates = cutDatesArg;
        this.openDate = openDateArg;
    }

    /// Builds the index.
    ///
    /// @param cuts each day-end record's first date and position, ascending ([DayEnds#firstDates()])
    /// @param openDate the business date of the events after the last cut
    /// @return the index
    public static TradeDates of(final NavigableMap<LocalDate, Long> cuts, final LocalDate openDate) {
        long[] positions = new long[cuts.size()];
        LocalDate[] dates = new LocalDate[cuts.size()];
        int i = 0;
        for (final Map.Entry<LocalDate, Long> cut : cuts.entrySet()) {
            dates[i] = cut.getKey();
            positions[i] = cut.getValue();
            i++;
        }
        return new TradeDates(positions, dates, openDate);
    }

    /// The business date of the event at `position`.
    ///
    /// @param position the event's position in the settlement event source
    /// @return its business date
    public LocalDate dateOf(final long position) {
        for (int i = 0; i < cutPositions.length; i++) {
            if (position <= cutPositions[i]) {
                return cutDates[i];
            }
        }
        return openDate;
    }

    /// The business date of the event at `position`, as `YYYYMMDD`.
    ///
    /// @param position the event's position in the settlement event source
    /// @return its business date
    public long yyyymmddOf(final long position) {
        LocalDate date = dateOf(position);
        return date.getYear() * 10_000L + date.getMonthValue() * 100L + date.getDayOfMonth();
    }
}
