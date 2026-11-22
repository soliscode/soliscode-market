/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Auctions;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.BreakState;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0291: the U.S. Treasury week. Each trading day's session opens at 18:30 New York time the
/// evening before and runs to 17:30, without auctions; Monday's session opens on Sunday evening,
/// nothing opens on Friday evening, and a closed date suppresses the open before it.
///
/// Every answer is computed at a chosen instant, so a whole week is checked without waiting.
@Tag("unit")
class TreasuryWeekSessionsTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int UST = 3;
    private static final int AAPL = 1;
    /// Monday, 2026-01-12, and the days around it.
    private static final LocalDate SUNDAY = LocalDate.of(2026, 1, 11);
    private static final LocalDate MONDAY = SUNDAY.plusDays(1);
    private static final LocalDate TUESDAY = SUNDAY.plusDays(2);
    private static final LocalDate FRIDAY = SUNDAY.plusDays(5);
    private static final LocalDate NEXT_MONDAY = SUNDAY.plusDays(8);

    private static final Schedule TREASURY = new Schedule(LocalTime.of(18, 30), null, null, null, LocalTime.of(17, 30),
            null, true, Auctions.NONE, BreakState.CLOSED);

    private final TradingSessions week = sessions(TradingCalendar.WEEKDAYS);

    private static TradingSessions sessions(final TradingCalendar calendar) {
        return new TradingSessions(id -> id == UST ? TREASURY : Schedule.equityDefaults(), NY, () -> calendar);
    }

    private static Instant at(final LocalDate date, final int hour, final int minute) {
        return LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(NY).toInstant();
    }

    @Test
    @DisplayName("the week trades from sundays open to fridays close")
    void theWeekTradesFromSundaysOpenToFridaysClose() {
        assertThat(week.stateAt(UST, at(SUNDAY, 18, 29)).state()).as("Sunday before the open")
                .isEqualTo(TradingState.CLOSED);
        assertThat(week.stateAt(UST, at(SUNDAY, 18, 30)).state()).as("Sunday's open, Monday's session")
                .isEqualTo(TradingState.CONTINUOUS);
        assertThat(week.stateAt(UST, at(MONDAY, 3, 0)).state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(week.stateAt(UST, at(MONDAY, 17, 29)).state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(week.stateAt(UST, at(MONDAY, 17, 30)).state()).as("Monday's close: the break")
                .isEqualTo(TradingState.CLOSED);
        assertThat(week.stateAt(UST, at(MONDAY, 18, 30)).state()).as("Tuesday's session opens")
                .isEqualTo(TradingState.CONTINUOUS);
        assertThat(week.stateAt(UST, at(FRIDAY, 17, 30)).state()).as("Friday's close")
                .isEqualTo(TradingState.CLOSED);
        assertThat(week.stateAt(UST, at(FRIDAY, 18, 30)).state()).as("no session opens on Friday evening")
                .isEqualTo(TradingState.CLOSED);
        assertThat(week.stateAt(UST, at(FRIDAY.plusDays(1), 12, 0)).state()).as("Saturday")
                .isEqualTo(TradingState.CLOSED);
        assertThat(week.stateAt(UST, at(NEXT_MONDAY.minusDays(1), 18, 30)).state()).as("the next Sunday")
                .isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("the next open is the evening before and skips the weekend")
    void theNextOpenIsTheEveningBeforeAndSkipsTheWeekend() {
        assertThat(Instant.ofEpochMilli(week.nextOpenMillis(UST, at(SUNDAY, 9, 0)))).isEqualTo(at(SUNDAY, 18, 30));
        assertThat(Instant.ofEpochMilli(week.nextOpenMillis(UST, at(MONDAY, 17, 45)))).isEqualTo(at(MONDAY, 18, 30));
        assertThat(Instant.ofEpochMilli(week.nextOpenMillis(UST, at(FRIDAY, 17, 45))))
                .as("from Friday's break, the next Sunday").isEqualTo(at(NEXT_MONDAY.minusDays(1), 18, 30));
    }

    @Test
    @DisplayName("the trading date rolls at the break")
    void theTradingDateRollsAtTheBreak() {
        assertThat(week.tradingDateAt(UST, at(SUNDAY, 19, 0))).as("Sunday evening trades for Monday")
                .isEqualTo(MONDAY);
        assertThat(week.tradingDateAt(UST, at(MONDAY, 17, 29))).isEqualTo(MONDAY);
        assertThat(week.tradingDateAt(UST, at(MONDAY, 17, 30))).as("the break belongs to the next session")
                .isEqualTo(TUESDAY);
        assertThat(week.tradingDateAt(UST, at(MONDAY, 22, 0))).isEqualTo(TUESDAY);
        assertThat(week.tradingDateAt(UST, at(FRIDAY, 18, 0))).as("Friday's break: the next Monday")
                .isEqualTo(NEXT_MONDAY);
        assertThat(week.tradingDateAt(AAPL, at(MONDAY, 22, 0))).as("an equity after its close: the next day")
                .isEqualTo(TUESDAY);
    }

    @Test
    @DisplayName("session ends and the last ended session are on the trading date")
    void sessionEndsAndTheLastEndedSessionAreOnTheTradingDate() {
        assertThat(week.sessionEnd(UST, MONDAY)).isEqualTo(at(MONDAY, 17, 30));
        assertThat(week.sessionEnd(UST, SUNDAY.minusDays(1))).as("Saturday is no trading day").isNull();
        assertThat(week.lastSessionEnded(UST, at(MONDAY, 20, 0))).isEqualTo(MONDAY);
        assertThat(week.lastSessionEnded(UST, at(MONDAY, 17, 0))).as("Monday's session is still on")
                .isEqualTo(FRIDAY.minusDays(7));
        assertThat(week.lastSessionEnded(UST, at(SUNDAY, 20, 0))).as("on Sunday evening, last Friday's")
                .isEqualTo(FRIDAY.minusDays(7));
    }

    @Test
    @DisplayName("a closed monday has no sunday evening open")
    void aClosedMondayHasNoSundayEveningOpen() {
        TradingCalendar monday = date -> TradingCalendar.WEEKDAYS.isTradingDay(date) && !date.equals(MONDAY);
        TradingSessions holiday = sessions(monday);
        assertThat(holiday.stateAt(UST, at(SUNDAY, 19, 0)).state()).isEqualTo(TradingState.CLOSED);
        assertThat(holiday.stateAt(UST, at(MONDAY, 12, 0)).state()).isEqualTo(TradingState.CLOSED);
        assertThat(Instant.ofEpochMilli(holiday.nextOpenMillis(UST, at(SUNDAY, 9, 0))))
                .as("Tuesday's session, Monday evening").isEqualTo(at(MONDAY, 18, 30));
    }

    @Test
    @DisplayName("a special early close ends that session early")
    void aSpecialEarlyCloseEndsThatSessionEarly() {
        TradingCalendar early = new TradingCalendar() {
            @Override
            public boolean isTradingDay(final LocalDate date) {
                return TradingCalendar.WEEKDAYS.isTradingDay(date);
            }

            @Override
            public LocalTime specialClose(final LocalDate date) {
                return date.getDayOfWeek() == DayOfWeek.FRIDAY ? LocalTime.of(14, 0) : null;
            }

            @Override
            public Set<LocalDate> specialSessionDates() {
                return Set.of(FRIDAY);
            }
        };
        TradingSessions sessions = sessions(early);
        assertThat(sessions.stateAt(UST, at(FRIDAY, 13, 0)).state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(sessions.sessionEnd(UST, FRIDAY)).as("without auctions, the close is the session's end")
                .isEqualTo(at(FRIDAY, 14, 0));
        assertThat(sessions.stateAt(UST, at(FRIDAY, 14, 0)).state()).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("the break state comes from the schedule")
    void theBreakStateComesFromTheSchedule() {
        assertThat(week.breakState(UST)).isEqualTo(BreakState.CLOSED);
        assertThat(week.breakState(AAPL)).isEqualTo(BreakState.PRE_OPEN);
    }

    @Test
    @DisplayName("a schedule out of session order is refused")
    void aScheduleOutOfSessionOrderIsRefused() {
        assertThat(TREASURY.problems()).isEmpty();
        assertThat(Schedule.equityDefaults().problems()).isEmpty();
        Schedule tooLong = new Schedule(LocalTime.of(17, 0), null, null, null, LocalTime.of(17, 30), null, true,
                Auctions.NONE, null);
        assertThat(tooLong.problems()).singleElement().asString().contains("must be before open-time");
        Schedule sameDayBackwards = new Schedule(LocalTime.of(18, 30), null, null, null, LocalTime.of(17, 30), null,
                false, Auctions.NONE, null);
        assertThat(sameDayBackwards.problems()).singleElement().asString().contains("set opens-previous-day");
        Schedule auctionsOutOfOrder = new Schedule(LocalTime.of(9, 30), LocalTime.of(9, 30), LocalTime.of(16, 5),
                LocalTime.of(16, 0), LocalTime.of(16, 30), List.of());
        assertThat(auctionsOutOfOrder.problems()).containsExactly("closing-uncross-time 16:00 is before the pre-close");
    }

    @Test
    @DisplayName("a session with auctions that opens the previous day has its calls on the trading date")
    void aSessionWithAuctionsThatOpensThePreviousDayHasItsCallsOnTheTradingDate() {
        Schedule evening = new Schedule(LocalTime.of(18, 0), LocalTime.of(18, 0), LocalTime.of(16, 0),
                LocalTime.of(16, 5), LocalTime.of(16, 30), null, true, Auctions.ALL, null);
        assertThat(evening.problems()).isEmpty();
        TradingSessions sessions = new TradingSessions(id -> evening, NY, () -> TradingCalendar.WEEKDAYS);
        assertThat(sessions.stateAt(1, at(SUNDAY, 20, 0)).state()).isEqualTo(TradingState.CONTINUOUS);
        assertThat(sessions.stateAt(1, at(MONDAY, 16, 2)).state()).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(sessions.stateAt(1, at(MONDAY, 16, 10)).state()).isEqualTo(TradingState.CLOSED);
        assertThat(evening.dateOf(MONDAY, LocalTime.of(18, 0))).isEqualTo(SUNDAY);
        assertThat(evening.dateOf(MONDAY, LocalTime.of(16, 0))).isEqualTo(MONDAY);
    }
}
