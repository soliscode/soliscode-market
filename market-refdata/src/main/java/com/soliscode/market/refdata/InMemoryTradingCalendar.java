/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.TradingCalendar;

/// The trading calendar held in memory (ADR-040): a weekly pattern of trading days, a list of
/// closed dates, and a list of special sessions (dates on which the market opens or closes at
/// another time than usual).
///
/// Thread safety: immutable.
public final class InMemoryTradingCalendar implements TradingCalendar {

    private final Set<DayOfWeek> tradingDays;
    private final Set<LocalDate> closedDates;
    private final Map<LocalDate, SpecialSession> specialSessions;

    /// Creates a calendar.
    ///
    /// @param tradingDaysArg the days of the week the market trades on; not empty
    /// @param closedDatesArg dates the market does not trade on although their day of the week
    ///        is a trading day
    /// @param specialSessionsArg by date, the sessions that open or close at another time than
    ///        usual; each on a trading day
    /// @throws IllegalArgumentException if no day of the week is a trading day, or a special
    ///         session falls on a date that is not a trading day
    public InMemoryTradingCalendar(final Set<DayOfWeek> tradingDaysArg, final Set<LocalDate> closedDatesArg,
            final Map<LocalDate, SpecialSession> specialSessionsArg) {
        if (tradingDaysArg.isEmpty()) {
            throw new IllegalArgumentException("A trading calendar needs at least one trading day in the week");
        }
        this.tradingDays = EnumSet.copyOf(tradingDaysArg);
        this.closedDates = Set.copyOf(closedDatesArg);
        this.specialSessions = Map.copyOf(specialSessionsArg);
        for (final LocalDate date : new TreeSet<>(specialSessions.keySet())) {
            if (!isTradingDay(date)) {
                throw new IllegalArgumentException("Special session on " + date + ", which is not a trading day");
            }
        }
    }

    /// Monday to Friday with no closed dates and no special sessions.
    ///
    /// @return the calendar
    public static InMemoryTradingCalendar weekdays() {
        return new InMemoryTradingCalendar(EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY), Set.of(), Map.of());
    }

    @Override
    public boolean isTradingDay(final LocalDate date) {
        return tradingDays.contains(date.getDayOfWeek()) && !closedDates.contains(date);
    }

    @Override
    public @Nullable LocalTime specialOpen(final LocalDate date) {
        SpecialSession session = specialSessions.get(date);
        return session == null ? null : session.open();
    }

    @Override
    public @Nullable LocalTime specialClose(final LocalDate date) {
        SpecialSession session = specialSessions.get(date);
        return session == null ? null : session.close();
    }

    @Override
    public Set<LocalDate> specialSessionDates() {
        return specialSessions.keySet();
    }

    /// The days of the week the market trades on.
    ///
    /// @return the weekly pattern
    public Set<DayOfWeek> tradingDays() {
        return EnumSet.copyOf(tradingDays);
    }

    /// The closed dates.
    ///
    /// @return the dates, in order
    public Set<LocalDate> closedDates() {
        return new TreeSet<>(closedDates);
    }

    /// The special sessions.
    ///
    /// @return the sessions by date, in order
    public Map<LocalDate, SpecialSession> specialSessions() {
        return new TreeMap<>(specialSessions);
    }

    /// A session that opens or closes at another time than usual.
    ///
    /// @param open the time continuous trading starts that day, or `null` for the usual time
    /// @param close the time of the closing uncross that day, or `null` for the usual time
    public record SpecialSession(@Nullable LocalTime open, @Nullable LocalTime close) {

        /// Checks the session.
        ///
        /// @throws IllegalArgumentException if it gives neither time, or an open that is not
        ///         earlier than its close
        public SpecialSession {
            if (open == null && close == null) {
                throw new IllegalArgumentException("A special session needs an open, a close, or both");
            }
            if (open != null && close != null && !open.isBefore(close)) {
                throw new IllegalArgumentException(
                        "A special session's open (" + open + ") must be earlier than its close (" + close + ")");
            }
        }
    }
}
