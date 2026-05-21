package com.soliscode.market.eod;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

/// Simple business calendar for settlement date calculation.
///
/// Default implementation: weekends (Saturday, Sunday) are non-business days.
/// Holiday lists can be injected at construction.
public class BusinessCalendar {

    private final Set<LocalDate> holidays;

    /// Creates a calendar with no holidays.
    public BusinessCalendar() {
        this.holidays = new HashSet<>();
    }

    /// Creates a calendar with the given set of holidays.
    ///
    /// @param holidaysArg dates to treat as non-business days
    public BusinessCalendar(final Set<LocalDate> holidaysArg) {
        this.holidays = new HashSet<>(holidaysArg);
    }

    /// Returns the settlement date for the given execution date with the given lag.
    ///
    /// @param executionDate the trade execution date
    /// @param settlementLagDays the number of business days to add (T+N)
    ///
    /// @return the settlement date
    public LocalDate settlementDate(final LocalDate executionDate, final int settlementLagDays) {
        LocalDate date = executionDate;
        int daysAdded = 0;
        while (daysAdded < settlementLagDays) {
            date = date.plusDays(1);
            if (isBusinessDay(date)) {
                daysAdded++;
            }
        }
        return date;
    }

    /// Returns true if the given date is a business day.
    ///
    /// @param date the date to check
    /// @return `true` if the date is neither a weekend nor a holiday
    public boolean isBusinessDay(final LocalDate date) {
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
            return false;
        }
        return !holidays.contains(date);
    }
}
