/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import com.soliscode.market.api.DayClose;

/// T-0523 (ADR 061, section 2): the business date a shard has closed, kept in its state and in its
/// snapshots. Dates are `yyyymmdd` as a number, 0 for none.
///
/// A [com.soliscode.market.api.CommandType#CLOSE_DAY] is applied here in log order ([#apply]): a date
/// at or before the closed date changes nothing; a later one closes every date up to it; a start on a
/// shard that has never closed a date makes the date its starting point.
///
/// Thread safety: the matching thread only.
public final class DayState {

    private long closedDate;
    private boolean atStart;
    private long startDate;
    private long firstClosedDate;
    private long previousClosedDate;

    /// Creates the state of a shard that has never closed a date.
    public DayState() {
        // all 0
    }

    /// Applies a close.
    ///
    /// @param date the command's date, `yyyymmdd`, above 0
    /// @param start whether the command is a start
    /// @return the outcome, a [DayClose] constant; [#previousClosedDate()] is the date before it
    public int apply(final long date, final boolean start) {
        previousClosedDate = closedDate;
        if (date <= closedDate) {
            return atStart ? DayClose.ALREADY_AT_START : DayClose.ALREADY;
        }
        if (start && closedDate == 0) {
            closedDate = date;
            atStart = true;
            startDate = date;
            return DayClose.STARTED;
        }
        closedDate = date;
        atStart = false;
        if (firstClosedDate == 0) {
            firstClosedDate = date;
        }
        return DayClose.CLOSED;
    }

    /// The last date closed (or the starting point), 0 if none.
    ///
    /// @return the date
    public long closedDate() {
        return closedDate;
    }

    /// The closed date before the last [#apply].
    ///
    /// @return the date
    public long previousClosedDate() {
        return previousClosedDate;
    }

    /// Whether the closed date is only a starting point (no close since the start).
    ///
    /// @return `true` at a starting point
    public boolean atStart() {
        return atStart;
    }

    /// The shard's starting point, 0 if it has none.
    ///
    /// @return the date
    public long startDate() {
        return startDate;
    }

    /// The date of the shard's first close, 0 if none.
    ///
    /// @return the date
    public long firstClosedDate() {
        return firstClosedDate;
    }

    /// The test-only `RESET`: as if no date had ever been closed.
    public void reset() {
        closedDate = 0L;
        atStart = false;
        startDate = 0L;
        firstClosedDate = 0L;
        previousClosedDate = 0L;
    }

    /// Writes the state.
    ///
    /// @param out the buffer
    void write(final SnapshotBuffer out) {
        out.putLong(closedDate).putBoolean(atStart).putLong(startDate).putLong(firstClosedDate);
    }

    /// Restores the state written by [#write].
    ///
    /// @param in the buffer
    void restore(final SnapshotBuffer in) {
        closedDate = in.getLong();
        atStart = in.getBoolean();
        startDate = in.getLong();
        firstClosedDate = in.getLong();
        previousClosedDate = closedDate;
    }
}
