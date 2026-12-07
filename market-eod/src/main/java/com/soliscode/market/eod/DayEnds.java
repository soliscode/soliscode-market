/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.Duration;
import java.time.LocalDate;
import java.util.NavigableMap;

import org.jspecify.annotations.Nullable;

/// T-0599 (ADR 062, section 1): where each business date's records are in one settlement source, found from the
/// source's own day-end records and never saved.
///
/// A date's records are those after [#start] up to and including [#end]. Both are worked out from the day-end
/// records (a shard's `DAY_CLOSED` that closed, an RFQ marker) whenever they are asked for: the records do not
/// change, so every run, retry, restart and takeover finds the same ones.
///
/// Thread safety: implementations are thread-safe.
public interface DayEnds {

    /// The position of the day-end record that ends `date`.
    ///
    /// @param date the business date
    /// @return the position, or -1 while no record in the source ends it
    long end(LocalDate date);

    /// The position the date's records start after: the end of the trading day before it, or 0 if no record ends
    /// that day. A day before `firstSettled` is never settled and bounds nothing: the date then starts after
    /// `latestFiled`, the latest date before it with a settlement file, or at 0 if there is none or no record
    /// ends it (ADR 062, section 1).
    ///
    /// @param date the business date
    /// @param firstSettled the first date settlement settles (ADR 061, section 3)
    /// @param latestFiled the latest date before `date` with a settlement file, or `null`
    /// @return the position
    long start(LocalDate date, LocalDate firstSettled, @Nullable LocalDate latestFiled);

    /// Waits until a record that ends `date` is in the source.
    ///
    /// @param date the business date
    /// @param timeout how long to wait
    /// @return its position, or -1 if none came in time
    long awaitEnd(LocalDate date, Duration timeout);

    /// Each day-end record's first date, with its position, ascending: a record ends its first date with the
    /// records before it, and its other dates with none.
    ///
    /// @return the dates; a copy
    NavigableMap<LocalDate, Long> firstDates();

    /// The position before which the source holds no record: 0 when it holds every record from the first; more
    /// for a recording that starts on a later record (ADR 062, section 2).
    ///
    /// @return the position
    default long firstPosition() {
        return 0L;
    }

    /// The position at and before which the source has let go of its records on its own (a shard's source on a
    /// cluster lets go as it reads, ADR 062 section 2): a date whose file needs one of them cannot be written again
    /// whole, and counts as settled. 0 for a source that lets go only when the processor tells it to.
    ///
    /// @return the position
    default long heldFrom() {
        return 0L;
    }
}
