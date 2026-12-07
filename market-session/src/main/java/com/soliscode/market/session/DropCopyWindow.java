/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.jspecify.annotations.Nullable;

/// T-0606 (ADR 064, section 3): the reports a drop-copy process keeps, in the order it read them, each at a place
/// that never changes (its index since the process started), so that a session's place stays good while older
/// reports are let go of.
///
/// A report is let go once its trading date is before the window's earliest date ([#letGoBefore]); one read late
/// with an older date than reports before it stays until it reaches the front, and senders pass it over.
///
/// Thread safety: one writer (the reader thread) and one sender thread; every method is synchronized.
final class DropCopyWindow {

    private final List<DropCopyReport> reports = new ArrayList<>();
    /// The place of `reports.get(head)`.
    private long base;
    private int head;
    /// How many reports of each trading date are kept.
    private final NavigableMap<LocalDate, Integer> dates = new TreeMap<>();

    /// Keeps a report at the next place.
    ///
    /// @param report the report
    synchronized void append(final DropCopyReport report) {
        reports.add(report);
        dates.merge(report.tradeDate(), 1, Integer::sum);
    }

    /// The place of the oldest report kept.
    ///
    /// @return the place
    synchronized long base() {
        return base;
    }

    /// The place the next report will have.
    ///
    /// @return the place
    synchronized long end() {
        return base + (reports.size() - head);
    }

    /// The report at a place.
    ///
    /// @param place the place
    /// @return the report, or `null` if it has been let go of or is not read yet
    synchronized @Nullable DropCopyReport at(final long place) {
        if (place < base) {
            return null;
        }
        long index = head + (place - base);
        return index < reports.size() ? reports.get((int) index) : null;
    }

    /// The trading dates of the reports kept, oldest first.
    ///
    /// @return a copy of the dates
    synchronized List<LocalDate> dates() {
        return new ArrayList<>(dates.keySet());
    }

    /// Lets go of every report kept (a test venue's reset): the next report's place stays where it was.
    synchronized void clear() {
        base = end();
        reports.clear();
        head = 0;
        dates.clear();
    }

    /// Lets go of the reports at the front whose date is before `earliest`.
    ///
    /// @param earliest the earliest date kept
    /// @return how many were let go of
    synchronized int letGoBefore(final LocalDate earliest) {
        int gone = 0;
        while (head < reports.size() && reports.get(head).tradeDate().isBefore(earliest)) {
            LocalDate date = reports.get(head).tradeDate();
            dates.computeIfPresent(date, (d, n) -> n == 1 ? null : n - 1);
            head++;
            base++;
            gone++;
        }
        if (head > 0 && head * 2 > reports.size()) {
            reports.subList(0, head).clear();
            head = 0;
        }
        return gone;
    }
}
