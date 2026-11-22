/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/// The venue's trading calendar (ADR-040): which dates are trading days, and on which of them
/// the market opens or closes at another time than usual.
///
/// Dates are dates in the venue's time zone. The calendar is venue-wide. An instrument's own
/// schedule gives its usual times; a special open or close moves them for one date.
///
/// Thread safety: implementations are safe for concurrent readers.
@FunctionalInterface
public interface TradingCalendar {

    /// How far ahead or back a trading day is looked for before giving up: ten years.
    int SEARCH_DAYS = 3_660;

    /// Monday to Friday, every week, with no closed dates and no special sessions: the calendar
    /// of a venue that configures none.
    TradingCalendar WEEKDAYS = date -> {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
    };

    /// Whether the market trades on `date`.
    ///
    /// @param date a date in the venue's time zone
    /// @return `true` if it is a trading day
    boolean isTradingDay(LocalDate date);

    /// The time the market opens on `date`, if that is not the usual time: the start of
    /// continuous trading. Each instrument's opening auction moves with it.
    ///
    /// @param date a date in the venue's time zone
    /// @return the special open, or `null` if the market opens at its usual time
    default @Nullable LocalTime specialOpen(final LocalDate date) {
        return null;
    }

    /// The time the market closes on `date`, if that is not the usual time: the moment of the
    /// closing uncross. Each instrument's pre-close and post-close move with it.
    ///
    /// @param date a date in the venue's time zone
    /// @return the special close, or `null` if the market closes at its usual time
    default @Nullable LocalTime specialClose(final LocalDate date) {
        return null;
    }

    /// The dates that have a special open, a special close, or both.
    ///
    /// @return the dates; empty if there are none
    default Set<LocalDate> specialSessionDates() {
        return Set.of();
    }

    /// The first trading day after `date`.
    ///
    /// @param date a date in the venue's time zone
    /// @return the next trading day, later than `date`
    /// @throws IllegalStateException if there is none within [#SEARCH_DAYS] days
    default LocalDate nextTradingDay(final LocalDate date) {
        LocalDate day = date;
        for (int i = 0; i < SEARCH_DAYS; i++) {
            day = day.plusDays(1);
            if (isTradingDay(day)) {
                return day;
            }
        }
        throw new IllegalStateException("No trading day within " + SEARCH_DAYS + " days after " + date);
    }

    /// The last trading day before `date`.
    ///
    /// @param date a date in the venue's time zone
    /// @return the previous trading day, earlier than `date`
    /// @throws IllegalStateException if there is none within [#SEARCH_DAYS] days
    default LocalDate previousTradingDay(final LocalDate date) {
        LocalDate day = date;
        for (int i = 0; i < SEARCH_DAYS; i++) {
            day = day.minusDays(1);
            if (isTradingDay(day)) {
                return day;
            }
        }
        throw new IllegalStateException("No trading day within " + SEARCH_DAYS + " days before " + date);
    }

    /// `date` if it is a trading day, otherwise the first trading day after it.
    ///
    /// @param date a date in the venue's time zone
    /// @return that trading day
    default LocalDate tradingDayOnOrAfter(final LocalDate date) {
        return isTradingDay(date) ? date : nextTradingDay(date);
    }

    /// Whether the market trades on the date that the instant `epochMillis` falls on in the
    /// venue's time zone.
    ///
    /// @param epochMillis a time, in epoch milliseconds
    /// @param venueZone the venue's time zone
    /// @return `true` if that date is a trading day
    default boolean isTradingDayAt(final long epochMillis, final ZoneId venueZone) {
        return isTradingDay(Instant.ofEpochMilli(epochMillis).atZone(venueZone).toLocalDate());
    }
}
