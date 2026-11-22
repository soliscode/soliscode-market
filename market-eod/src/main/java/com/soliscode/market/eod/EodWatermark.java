/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;
import java.util.Map;
import java.util.NavigableMap;

/// The settlement cuts: for each business date settled, the position in the settlement event
/// source of the last event that belongs to it (T-0246).
///
/// A business date's events are those after the cut of the date before it, up to and including
/// its own cut. The cut of a date is committed before its settlement file is written, so a run
/// that is interrupted and started again reads the same events and writes the same file.
///
/// Thread safety: single-threaded; called only from EodProcessor.
public interface EodWatermark {

    /// Returns the cut of the given business date: the position of its last event.
    /// Returns -1 if no watermark has been written for this business date.
    ///
    /// @param businessDate the business date to look up
    /// @return the last committed position, or -1 if none exists
    long lastCommittedPosition(LocalDate businessDate);

    /// Commits the cut of a business date atomically (temp-then-rename), before that date's
    /// settlement file is written.
    ///
    /// @param businessDate the business date being watermarked
    /// @param position the event log position to record
    void writeAtomic(LocalDate businessDate, long position);

    /// Every committed cut, by business date.
    ///
    /// @return the cuts, ascending by date; a copy
    NavigableMap<LocalDate, Long> committed();

    /// The position a business date's events start after: the cut of the latest date before it.
    ///
    /// @param businessDate the business date
    /// @return that position, or 0 if no earlier date has a cut
    default long positionBefore(final LocalDate businessDate) {
        Map.Entry<LocalDate, Long> before = committed().lowerEntry(businessDate);
        return Math.max(floor(), before == null ? 0L : Math.max(0L, before.getValue()));
    }

    /// T-0307 (ADR 049): the position no date's events start before: the RFQ source's at the first
    /// start of the release that settles RFQ trades, so that none journaled before it is settled
    /// (they have no account). 0 for none.
    ///
    /// @return the floor
    default long floor() {
        return 0L;
    }

    /// T-0307: whether a floor has been recorded (0 included), so that the first start records one
    /// and a later one keeps it.
    ///
    /// @return `true` once [#recordFloor] has been called
    default boolean hasFloor() {
        return true;
    }

    /// T-0307: records the floor ([#floor]).
    ///
    /// @param position the position
    default void recordFloor(final long position) {
        throw new UnsupportedOperationException("This watermark keeps no floor");
    }
}
