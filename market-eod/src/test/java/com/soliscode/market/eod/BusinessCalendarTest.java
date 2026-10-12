package com.soliscode.market.eod;

import java.time.LocalDate;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingCalendar;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class BusinessCalendarTest {

    /// 2025-01-13 is Monday, 2025-01-14 Tuesday, ..., 2025-01-17 Friday
    /// 2025-01-18 Saturday, 2025-01-19 Sunday

    @Test
    void should_recognizeWeekday_as_businessDay() {
        BusinessCalendar cal = new BusinessCalendar();
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 13))).isTrue(); // Monday
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 17))).isTrue(); // Friday
    }

    @Test
    void should_recognizeWeekend_as_nonBusinessDay() {
        BusinessCalendar cal = new BusinessCalendar();
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 18))).isFalse(); // Saturday
        assertThat(cal.isBusinessDay(LocalDate.of(2025, 1, 19))).isFalse(); // Sunday
    }

    @Test
    void should_recognizeHoliday_as_nonBusinessDay() {
        LocalDate holiday = LocalDate.of(2025, 1, 20); // Monday
        BusinessCalendar cal = new BusinessCalendar(weekdaysExcept(holiday));
        assertThat(cal.isBusinessDay(holiday)).isFalse();
    }

    @Test
    void should_calculateSettlementDate_tPlusTwo_skippingWeekend() {
        // Friday 2025-01-17, T+2 = Tuesday 2025-01-21 (skips Saturday+Sunday)
        BusinessCalendar cal = new BusinessCalendar();
        LocalDate result = cal.settlementDate(LocalDate.of(2025, 1, 17), 2);
        assertThat(result).isEqualTo(LocalDate.of(2025, 1, 21));
    }

    @Test
    void should_calculateSettlementDate_tPlusOne_midweek() {
        // Wednesday 2025-01-15, T+1 = Thursday 2025-01-16
        BusinessCalendar cal = new BusinessCalendar();
        LocalDate result = cal.settlementDate(LocalDate.of(2025, 1, 15), 1);
        assertThat(result).isEqualTo(LocalDate.of(2025, 1, 16));
    }

    @Test
    void should_calculateSettlementDate_tPlusZero_returnsSameDay() {
        // T+0 returns same day
        BusinessCalendar cal = new BusinessCalendar();
        LocalDate date = LocalDate.of(2025, 1, 15);
        assertThat(cal.settlementDate(date, 0)).isEqualTo(date);
    }

    @Test
    void should_skipHoliday_when_calculatingSettlementDate() {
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
    void should_followTheTradingCalendar_whenItsWeekIsNotMondayToFriday() {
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
