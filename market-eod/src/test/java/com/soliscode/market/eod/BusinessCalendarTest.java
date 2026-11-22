/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eod;

import java.time.LocalDate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingCalendar;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class BusinessCalendarTest {

    /// 2025-01-13 is Monday, 2025-01-14 Tuesday, ..., 2025-01-17 Friday
    /// 2025-01-18 Saturday, 2025-01-19 Sunday

    @Test
    @DisplayName("should recognize weekday as business day")
    void shouldRecognizeWeekdayAsBusinessDay() {
        BusinessCalendar cal = new BusinessCalendar();
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 13))).isTrue(); // Monday
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 17))).isTrue(); // Friday
    }

    @Test
    @DisplayName("should recognize weekend as non business day")
    void shouldRecognizeWeekendAsNonBusinessDay() {
        BusinessCalendar cal = new BusinessCalendar();
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 18))).isFalse(); // Saturday
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 19))).isFalse(); // Sunday
    }

    @Test
    @DisplayName("should recognize holiday as non business day")
    void shouldRecognizeHolidayAsNonBusinessDay() {
        LocalDate holiday = LocalDate.of(2025, 1, 20); // Monday
        BusinessCalendar cal = new BusinessCalendar(weekdaysExcept(holiday));
        assertThat(cal.isBusinessDay(holiday)).isFalse();
    }

    @Test
    @DisplayName("should calculate settlement date t plus two skipping weekend")
    void shouldCalculateSettlementDateTPlusTwoSkippingWeekend() {
        // Friday 2025-01-17, T+2 = Tuesday 2025-01-21 (skips Saturday+Sunday)
        BusinessCalendar cal = new BusinessCalendar();
        LocalDate result = cal.settlementDate(LocalDate.of(2025, 1, 17), 2);
        assertThat(result).isEqualTo(LocalDate.of(2025, 1, 21));
    }

    @Test
    @DisplayName("should calculate settlement date t plus one midweek")
    void shouldCalculateSettlementDateTPlusOneMidweek() {
        // Wednesday 2025-01-15, T+1 = Thursday 2025-01-16
        BusinessCalendar cal = new BusinessCalendar();
        LocalDate result = cal.settlementDate(LocalDate.of(2025, 1, 15), 1);
        assertThat(result).isEqualTo(LocalDate.of(2025, 1, 16));
    }

    @Test
    @DisplayName("should calculate settlement date t plus zero returns same day")
    void shouldCalculateSettlementDateTPlusZeroReturnsSameDay() {
        // T+0 returns same day
        BusinessCalendar cal = new BusinessCalendar();
        LocalDate date = LocalDate.of(2025, 1, 15);
        assertThat(cal.settlementDate(date, 0)).isEqualTo(date);
    }

    @Test
    @DisplayName("should skip holiday when calculating settlement date")
    void shouldSkipHolidayWhenCalculatingSettlementDate() {
        /// Thursday 2025-01-16, T+1 = Friday 2025-01-17 normally,
        /// but if 2025-01-17 is holiday, then Monday 2025-01-20
        LocalDate holiday = LocalDate.of(2025, 1, 17);
        BusinessCalendar cal = new BusinessCalendar(weekdaysExcept(holiday));
        LocalDate result = cal.settlementDate(LocalDate.of(2025, 1, 16), 1);
        assertThat(result).isEqualTo(LocalDate.of(2025, 1, 20)); // Monday
    }

    /// T-0240 / ADR-040: a business day is a trading day of the venue's calendar, whatever its
    /// weekly pattern.
    @Test
    @DisplayName("should follow the trading calendar when its week is not monday to friday")
    void shouldFollowTheTradingCalendarWhenItsWeekIsNotMondayToFriday() {
        // Trades Sunday to Thursday.
        TradingCalendar sundayToThursday = date -> date.getDayOfWeek() != java.time.DayOfWeek.FRIDAY
                && date.getDayOfWeek() != java.time.DayOfWeek.SATURDAY;
        BusinessCalendar cal = new BusinessCalendar(sundayToThursday);

        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 17))).as("Friday").isFalse();
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 19))).as("Sunday").isTrue();
        // Thursday 2025-01-16, T+1 = Sunday 2025-01-19.
        assertThat(cal.settlementDate(LocalDate.of(2025, 1, 16), 1)).isEqualTo(LocalDate.of(2025, 1, 19));
    }

    /// A Monday-to-Friday trading calendar with one closed date.
    private static TradingCalendar weekdaysExcept(final LocalDate holiday) {
        return date -> TradingCalendar.WEEKDAYS.isTradingDay(date) && !date.equals(holiday);
    }
}
