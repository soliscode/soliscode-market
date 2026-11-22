/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.refdata;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.refdata.InMemoryTradingCalendar.SpecialSession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0240 / ADR-040 — the trading calendar: weekly pattern, closed dates, special sessions.
@Tag("unit")
class InMemoryTradingCalendarTest {

    private static final LocalDate FRIDAY = LocalDate.of(2026, 1, 9);
    private static final LocalDate SATURDAY = LocalDate.of(2026, 1, 10);
    private static final LocalDate SUNDAY = LocalDate.of(2026, 1, 11);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 12);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 1, 13);
    private static final Set<DayOfWeek> WEEK = EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY);

    @Test
    @DisplayName("the default calendar trades monday to friday")
    void theDefaultCalendarTradesMondayToFriday() {
        for (final TradingCalendar calendar : new TradingCalendar[] {
            InMemoryTradingCalendar.weekdays(), TradingCalendar.WEEKDAYS}) {
            assertThat(calendar.isTradingDay(FRIDAY)).isTrue();
            assertThat(calendar.isTradingDay(SATURDAY)).isFalse();
            assertThat(calendar.isTradingDay(SUNDAY)).isFalse();
            assertThat(calendar.isTradingDay(MONDAY)).isTrue();
            assertThat(calendar.specialOpen(MONDAY)).isNull();
            assertThat(calendar.specialClose(MONDAY)).isNull();
            assertThat(calendar.specialSessionDates()).isEmpty();
        }
    }

    @Test
    @DisplayName("the weekly pattern decides which days trade")
    void theWeeklyPatternDecidesWhichDaysTrade() {
        TradingCalendar sundayToThursday = new InMemoryTradingCalendar(
                EnumSet.of(DayOfWeek.SUNDAY, DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                        DayOfWeek.THURSDAY), Set.of(), Map.of());

        assertThat(sundayToThursday.isTradingDay(FRIDAY)).isFalse();
        assertThat(sundayToThursday.isTradingDay(SATURDAY)).isFalse();
        assertThat(sundayToThursday.isTradingDay(SUNDAY)).isTrue();
        assertThat(sundayToThursday.nextTradingDay(LocalDate.of(2026, 1, 8))).isEqualTo(SUNDAY);
    }

    @Test
    @DisplayName("a closed date is not a trading day")
    void aClosedDateIsNotATradingDay() {
        TradingCalendar calendar = new InMemoryTradingCalendar(WEEK, Set.of(MONDAY), Map.of());

        assertThat(calendar.isTradingDay(MONDAY)).isFalse();
        assertThat(calendar.isTradingDay(TUESDAY)).isTrue();
    }

    @Test
    @DisplayName("the next and previous trading day skip weekends and closed dates")
    void theNextAndPreviousTradingDaySkipWeekendsAndClosedDates() {
        TradingCalendar calendar = new InMemoryTradingCalendar(WEEK, Set.of(MONDAY), Map.of());

        assertThat(calendar.nextTradingDay(FRIDAY)).as("over the weekend and the closed Monday").isEqualTo(TUESDAY);
        assertThat(calendar.nextTradingDay(SATURDAY)).isEqualTo(TUESDAY);
        assertThat(calendar.previousTradingDay(TUESDAY)).isEqualTo(FRIDAY);
        assertThat(calendar.previousTradingDay(SUNDAY)).isEqualTo(FRIDAY);
        assertThat(calendar.nextTradingDay(LocalDate.of(2026, 1, 7))).as("the next day is one").isEqualTo(
                LocalDate.of(2026, 1, 8));
        assertThat(calendar.tradingDayOnOrAfter(FRIDAY)).isEqualTo(FRIDAY);
        assertThat(calendar.tradingDayOnOrAfter(SATURDAY)).isEqualTo(TUESDAY);
    }

    @Test
    @DisplayName("a trading day is judged on the date in the venue zone")
    void aTradingDayIsJudgedOnTheDateInTheVenueZone() {
        TradingCalendar calendar = InMemoryTradingCalendar.weekdays();
        ZoneId newYork = ZoneId.of("America/New_York");
        ZoneId utc = ZoneId.of("UTC");
        // 03:00 UTC on Saturday is still Friday evening in New York.
        long fridayEveningInNewYork = Instant.parse("2026-01-10T03:00:00Z").toEpochMilli();
        // 23:30 UTC on Sunday is Sunday in New York, and already Monday in Tokyo.
        long sundayNightUtc = Instant.parse("2026-01-11T23:30:00Z").toEpochMilli();

        assertThat(calendar.isTradingDayAt(fridayEveningInNewYork, newYork)).isTrue();
        assertThat(calendar.isTradingDayAt(fridayEveningInNewYork, utc)).isFalse();
        assertThat(calendar.isTradingDayAt(sundayNightUtc, newYork)).isFalse();
        assertThat(calendar.isTradingDayAt(sundayNightUtc, ZoneId.of("Asia/Tokyo"))).isTrue();
        // The last and the first millisecond of a New York Friday.
        assertThat(calendar.isTradingDayAt(Instant.parse("2026-01-10T04:59:59.999Z").toEpochMilli(), newYork))
                .isTrue();
        assertThat(calendar.isTradingDayAt(Instant.parse("2026-01-10T05:00:00Z").toEpochMilli(), newYork))
                .isFalse();
    }

    @Test
    @DisplayName("a special session gives the days open or close or both")
    void aSpecialSessionGivesTheDaysOpenOrCloseOrBoth() {
        TradingCalendar calendar = new InMemoryTradingCalendar(WEEK, Set.of(), Map.of(
                MONDAY, new SpecialSession(LocalTime.of(11, 0), null),
                TUESDAY, new SpecialSession(null, LocalTime.of(13, 0)),
                FRIDAY, new SpecialSession(LocalTime.of(10, 0), LocalTime.of(18, 0))));

        assertThat(calendar.specialOpen(MONDAY)).isEqualTo(LocalTime.of(11, 0));
        assertThat(calendar.specialClose(MONDAY)).isNull();
        assertThat(calendar.specialOpen(TUESDAY)).isNull();
        assertThat(calendar.specialClose(TUESDAY)).isEqualTo(LocalTime.of(13, 0));
        assertThat(calendar.specialOpen(FRIDAY)).isEqualTo(LocalTime.of(10, 0));
        assertThat(calendar.specialClose(FRIDAY)).isEqualTo(LocalTime.of(18, 0));
        assertThat(calendar.specialSessionDates()).containsExactlyInAnyOrder(MONDAY, TUESDAY, FRIDAY);
        assertThat(calendar.isTradingDay(MONDAY)).as("a special session is a trading day").isTrue();
    }

    @Test
    @DisplayName("a calendar with no trading day in the week is refused")
    void aCalendarWithNoTradingDayInTheWeekIsRefused() {
        assertThatThrownBy(() -> new InMemoryTradingCalendar(Set.of(), Set.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least one trading day");
    }

    @Test
    @DisplayName("a special session on a date that does not trade is refused")
    void aSpecialSessionOnADateThatDoesNotTradeIsRefused() {
        assertThatThrownBy(() -> new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(SATURDAY, new SpecialSession(null, LocalTime.of(13, 0)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not a trading day");
        assertThatThrownBy(() -> new InMemoryTradingCalendar(WEEK, Set.of(MONDAY),
                Map.of(MONDAY, new SpecialSession(null, LocalTime.of(13, 0)))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a special session with no times or an open not before its close is refused")
    void aSpecialSessionWithNoTimesOrAnOpenNotBeforeItsCloseIsRefused() {
        assertThatThrownBy(() -> new SpecialSession(null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SpecialSession(LocalTime.of(13, 0), LocalTime.of(13, 0)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("earlier than its close");
    }

    @Test
    @DisplayName("a calendar with no trading day in reach says so")
    void aCalendarWithNoTradingDayInReachSaysSo() {
        TradingCalendar never = date -> false;

        assertThatThrownBy(() -> never.nextTradingDay(MONDAY)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> never.previousTradingDay(MONDAY)).isInstanceOf(IllegalStateException.class);
    }
}
