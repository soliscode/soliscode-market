/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.NavigableMap;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.EodCutEvent;

/// T-0599 — the day ends of a test's list of events: each [EodCutEvent] is a marker of its date, at its index plus
/// a base (the source's position of the list's first event), read afresh at every call as a source's index is.
final class ListDayEnds implements DayEnds {

    private final List<Object> events;
    private final int base;
    private final BusinessCalendar calendar;

    /// @param eventsArg the source's events
    /// @param baseArg the position of the first event
    /// @param calendarArg the business days
    ListDayEnds(final List<Object> eventsArg, final int baseArg, final BusinessCalendar calendarArg) {
        this.events = eventsArg;
        this.base = baseArg;
        this.calendar = calendarArg;
    }

    private DayEndIndex index() {
        DayEndIndex index = new DayEndIndex(calendar);
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i) instanceof EodCutEvent cut) {
                index.addMarker(i + base, cut.businessDateYYYYMMDD());
            }
        }
        return index;
    }

    @Override
    public long end(final LocalDate date) {
        return index().end(date);
    }

    @Override
    public long start(final LocalDate date, final LocalDate firstSettled, final @Nullable LocalDate latestFiled) {
        return index().start(date, firstSettled, latestFiled);
    }

    @Override
    public long awaitEnd(final LocalDate date, final Duration timeout) {
        return end(date);
    }

    @Override
    public NavigableMap<LocalDate, Long> firstDates() {
        return index().firstDates();
    }

    /// A marker of a date.
    ///
    /// @param date the date
    /// @return the marker
    static EodCutEvent cut(final LocalDate date) {
        return new EodCutEvent(0L, DayEndIndex.toNumber(date), 0L);
    }
}
