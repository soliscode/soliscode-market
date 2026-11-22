/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;

import com.soliscode.market.api.TradingCalendar;

/// Business calendar for settlement date calculation.
///
/// A business day is a trading day of the venue's trading calendar (ADR-040): the venue has
/// one answer to "is this a business day". This class adds the settlement lag on top.
public class BusinessCalendar {

    private final TradingCalendar tradingCalendar;

    /// Creates a calendar on which Monday to Friday are business days.
    public BusinessCalendar() {
        this(TradingCalendar.WEEKDAYS);
    }

    /// Creates a calendar whose business days are the venue's trading days.
    ///
    /// @param tradingCalendarArg the venue's trading calendar
    public BusinessCalendar(final TradingCalendar tradingCalendarArg) {
        this.tradingCalendar = tradingCalendarArg;
    }

    /// Returns the settlement date for the given execution date with the given lag.
    ///
    /// @param executionDate the trade execution date
    /// @param settlementLagDays the number of business days to add (T+N)
    ///
    /// @return the settlement date
    public LocalDate settlementDate(final LocalDate executionDate, final int settlementLagDays) {
        LocalDate date = executionDate;
        for (int daysAdded = 0; daysAdded < settlementLagDays; daysAdded++) {
            date = tradingCalendar.nextTradingDay(date);
        }
        return date;
    }

    /// Returns true if the given date is a business day.
    ///
    /// @param date the date to check
    /// @return `true` if the date is a trading day of the venue's calendar
    public boolean isBusinessDay(final LocalDate date) {
        return tradingCalendar.isTradingDay(date);
    }
}
