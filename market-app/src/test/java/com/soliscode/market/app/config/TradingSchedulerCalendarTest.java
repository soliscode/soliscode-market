/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.ScaledVenueClock;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.app.config.TradingScheduler.Boundary;
import com.soliscode.market.refdata.InMemoryTradingCalendar;
import com.soliscode.market.refdata.InMemoryTradingCalendar.SpecialSession;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionDispatcher;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0240 / ADR-040 — the trading scheduler under a trading calendar: no boundaries on a day
/// that does not trade, moved boundaries on a day with a special open or close, and "the next
/// open" taken from the calendar.
///
/// January 2026: Friday the 9th, the weekend of the 10th and 11th, Monday the 12th.
@Tag("unit")
class TradingSchedulerCalendarTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int EQUITY = 1;
    private static final int FUTURES = 2;
    private static final Set<DayOfWeek> WEEK = EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY);
    private static final LocalDate FRIDAY = LocalDate.of(2026, 1, 9);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 12);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 1, 13);
    /// 08:00 open, 08:05 opening uncross, 16:45 pre-close, 17:00 close, 17:10 post-close end,
    /// intraday auctions at 10:00 and 14:00.
    private static final Schedule FUTURES_SCHEDULE = new Schedule(
            LocalTime.of(8, 0), LocalTime.of(8, 5), LocalTime.of(16, 45), LocalTime.of(17, 0),
            LocalTime.of(17, 10), List.of(LocalTime.of(10, 0), LocalTime.of(14, 0)));

    private final RecordingTransport transport = new RecordingTransport();
    private @Nullable TradingScheduler scheduler;

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.stop();
        }
    }

    // ---- days that do not trade ----

    @Test
    @DisplayName("after fridays close every boundary is next due on monday")
    void afterFridaysCloseEveryBoundaryIsNextDueOnMonday() {
        TradingScheduler s = scheduler(at(FRIDAY, 17, 0), TradingCalendar.WEEKDAYS);

        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).isEqualTo(instant(MONDAY, 9, 30));
        assertThat(s.nextFiring(EQUITY, Boundary.OPENING_UNCROSS, null)).isEqualTo(
                MONDAY.atTime(9, 30, 30).atZone(NY).toInstant());
        assertThat(s.nextFiring(EQUITY, Boundary.PRE_CLOSE, null)).isEqualTo(instant(MONDAY, 15, 55));
        assertThat(s.nextFiring(EQUITY, Boundary.CLOSING_UNCROSS, null)).isEqualTo(instant(MONDAY, 16, 0));
        assertThat(s.nextFiring(EQUITY, Boundary.POST_CLOSE_END, null)).isEqualTo(instant(MONDAY, 16, 30));
        assertThat(s.nextFiring(FUTURES, Boundary.INTRADAY_AUCTION, LocalTime.of(10, 0)))
                .isEqualTo(instant(MONDAY, 10, 0));
    }

    @Test
    @DisplayName("on a trading day a boundary still ahead is due today and one passed on the next trading day")
    void onATradingDayABoundaryStillAheadIsDueTodayAndOnePassedOnTheNextTradingDay() {
        TradingScheduler s = scheduler(at(FRIDAY, 12, 0), TradingCalendar.WEEKDAYS);

        assertThat(s.nextFiring(EQUITY, Boundary.PRE_CLOSE, null)).isEqualTo(instant(FRIDAY, 15, 55));
        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).as("today's open has passed")
                .isEqualTo(instant(MONDAY, 9, 30));
    }

    @Test
    @DisplayName("a closed date is skipped like a weekend")
    void aClosedDateIsSkippedLikeAWeekend() {
        TradingCalendar mondayClosed = new InMemoryTradingCalendar(WEEK, Set.of(MONDAY), Map.of());
        TradingScheduler s = scheduler(at(FRIDAY, 17, 0), mondayClosed);

        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).isEqualTo(instant(TUESDAY, 9, 30));
        assertThat(s.nextOpenMillis(EQUITY)).isEqualTo(instant(TUESDAY, 9, 30).toEpochMilli());
    }

    @Test
    @DisplayName("on a day that does not trade the schedule fires nothing")
    void onADayThatDoesNotTradeTheScheduleFiresNothing() {
        // Saturday, a second before the usual open, on a running clock.
        ScaledVenueClock clock = new ScaledVenueClock(
                LocalDate.of(2026, 1, 10).atTime(9, 29, 59, 700_000_000).atZone(NY).toInstant(),
                Instant.ofEpochMilli(System.currentTimeMillis()), 1.0);
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(), List.of(EQUITY),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(EQUITY, Schedule.equityDefaults()),
                NY, clock, null);
        scheduler = s;
        s.start();

        LockSupport.parkNanos(900_000_000L);

        assertThat(transport.commands).as("no open on a Saturday").isEmpty();
        assertThat(s.scheduledTaskCount()).as("the boundaries are armed for Monday").isEqualTo(5);

        // Monday, a moment before the open: it fires.
        clock.setTime(MONDAY.atTime(9, 29, 59, 800_000_000).atZone(NY).toInstant());
        awaitTransitionTo(TradingState.CONTINUOUS);
    }

    // ---- special closes ----

    @Test
    @DisplayName("on a day with an early close each instruments closing boundaries move with its own lead and tail")
    void onADayWithAnEarlyCloseEachInstrumentsClosingBoundariesMoveWithItsOwnLeadAndTail() {
        TradingCalendar earlyClose = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(null, LocalTime.of(13, 0))));
        TradingScheduler s = scheduler(at(MONDAY, 7, 0), earlyClose);

        assertThat(s.nextFiring(EQUITY, Boundary.PRE_CLOSE, null)).isEqualTo(instant(MONDAY, 12, 55));
        assertThat(s.nextFiring(EQUITY, Boundary.CLOSING_UNCROSS, null)).isEqualTo(instant(MONDAY, 13, 0));
        assertThat(s.nextFiring(EQUITY, Boundary.POST_CLOSE_END, null)).isEqualTo(instant(MONDAY, 13, 30));
        assertThat(s.nextFiring(FUTURES, Boundary.PRE_CLOSE, null)).isEqualTo(instant(MONDAY, 12, 45));
        assertThat(s.nextFiring(FUTURES, Boundary.CLOSING_UNCROSS, null)).isEqualTo(instant(MONDAY, 13, 0));
        assertThat(s.nextFiring(FUTURES, Boundary.POST_CLOSE_END, null)).isEqualTo(instant(MONDAY, 13, 10));
        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).as("the open is not moved")
                .isEqualTo(instant(MONDAY, 9, 30));
        // The 14:00 intraday auction falls after the moved pre-close: next held on Tuesday.
        assertThat(s.nextFiring(FUTURES, Boundary.INTRADAY_AUCTION, LocalTime.of(14, 0)))
                .isEqualTo(instant(TUESDAY, 14, 0));
        assertThat(s.nextFiring(FUTURES, Boundary.INTRADAY_AUCTION, LocalTime.of(10, 0)))
                .isEqualTo(instant(MONDAY, 10, 0));
    }

    @Test
    @DisplayName("on a day with a late close the closing boundaries move later and the next day is usual again")
    void onADayWithALateCloseTheClosingBoundariesMoveLaterAndTheNextDayIsUsualAgain() {
        TradingCalendar lateClose = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(null, LocalTime.of(18, 30))));
        TradingScheduler s = scheduler(at(MONDAY, 16, 10), lateClose);

        assertThat(s.nextFiring(EQUITY, Boundary.PRE_CLOSE, null)).as("past the usual close, still ahead today")
                .isEqualTo(instant(MONDAY, 18, 25));
        assertThat(s.nextFiring(EQUITY, Boundary.CLOSING_UNCROSS, null)).isEqualTo(instant(MONDAY, 18, 30));
        assertThat(s.nextFiring(EQUITY, Boundary.POST_CLOSE_END, null)).isEqualTo(instant(MONDAY, 19, 0));

        TradingScheduler nextDay = scheduler(at(MONDAY, 19, 30), lateClose);
        assertThat(nextDay.nextFiring(EQUITY, Boundary.CLOSING_UNCROSS, null)).isEqualTo(instant(TUESDAY, 16, 0));
    }

    @Test
    @DisplayName("an early close fires the closing auction at its moved time")
    void anEarlyCloseFiresTheClosingAuctionAtItsMovedTime() {
        TradingCalendar earlyClose = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(null, LocalTime.of(13, 0))));
        // Monday 12:54:59.8: the moved pre-close is at 12:55.
        ScaledVenueClock clock = new ScaledVenueClock(
                MONDAY.atTime(12, 54, 59, 800_000_000).atZone(NY).toInstant(),
                Instant.ofEpochMilli(System.currentTimeMillis()), 1.0);
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(), List.of(EQUITY),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(EQUITY, Schedule.equityDefaults()),
                NY, clock, null);
        scheduler = s;
        s.setTradingCalendar(earlyClose);
        s.start();

        awaitTransitionTo(TradingState.CLOSING_AUCTION);
    }

    // ---- special opens ----

    @Test
    @DisplayName("on a day with a late open the opening boundaries move keeping the opening auctions length")
    void onADayWithALateOpenTheOpeningBoundariesMoveKeepingTheOpeningAuctionsLength() {
        TradingCalendar lateOpen = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(LocalTime.of(11, 0), null)));
        TradingScheduler s = scheduler(at(MONDAY, 9, 45), lateOpen);

        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).as("past the usual open, still ahead today")
                .isEqualTo(instant(MONDAY, 11, 0));
        assertThat(s.nextFiring(EQUITY, Boundary.OPENING_UNCROSS, null)).isEqualTo(
                MONDAY.atTime(11, 0, 30).atZone(NY).toInstant());
        assertThat(s.nextFiring(FUTURES, Boundary.OPEN, null)).isEqualTo(instant(MONDAY, 11, 0));
        assertThat(s.nextFiring(FUTURES, Boundary.OPENING_UNCROSS, null)).isEqualTo(instant(MONDAY, 11, 5));
        assertThat(s.nextFiring(EQUITY, Boundary.CLOSING_UNCROSS, null)).as("the close is not moved")
                .isEqualTo(instant(MONDAY, 16, 0));
        // The 10:00 intraday auction falls before the moved open: next held on Tuesday.
        assertThat(s.nextFiring(FUTURES, Boundary.INTRADAY_AUCTION, LocalTime.of(10, 0)))
                .isEqualTo(instant(TUESDAY, 10, 0));
    }

    @Test
    @DisplayName("on a day with an early open the open is earlier")
    void onADayWithAnEarlyOpenTheOpenIsEarlier() {
        TradingCalendar earlyOpen = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(LocalTime.of(7, 0), null)));
        TradingScheduler s = scheduler(at(FRIDAY, 17, 0), earlyOpen);

        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).isEqualTo(instant(MONDAY, 7, 0));
        assertThat(s.nextOpenMillis(EQUITY)).isEqualTo(instant(MONDAY, 7, 0).toEpochMilli());
    }

    @Test
    @DisplayName("a special session that does not fit an instrument is refused when the calendar is set")
    void aSpecialSessionThatDoesNotFitAnInstrumentIsRefusedWhenTheCalendarIsSet() {
        // A 08:30 close: the equity instrument has not opened by then.
        TradingCalendar tooEarly = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(null, LocalTime.of(8, 30))));
        TradingScheduler s = scheduler(at(FRIDAY, 17, 0), TradingCalendar.WEEKDAYS);

        assertThatThrownBy(() -> s.setTradingCalendar(tooEarly))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2026-01-12").hasMessageContaining("instrument " + EQUITY)
                .hasMessageContaining("not earlier than the pre-close");
        assertThat(s.tradingCalendar()).as("the calendar in use is unchanged").isSameAs(TradingCalendar.WEEKDAYS);
    }

    // ---- the next open, and good-till-date orders at the close ----

    @Test
    @DisplayName("at fridays close an order good till the weekend expires and one good till monday stays")
    void atFridaysCloseAnOrderGoodTillTheWeekendExpiresAndOneGoodTillMondayStays() {
        GtdExpiryMonitor monitor = monitor(at(FRIDAY, 16, 30), TradingCalendar.WEEKDAYS);
        monitor.register(endOf(FRIDAY), 501L, 3, EQUITY);                    // good till Friday
        monitor.register(endOf(LocalDate.of(2026, 1, 10)), 502L, 3, EQUITY); // good till Saturday
        monitor.register(endOf(LocalDate.of(2026, 1, 11)), 503L, 3, EQUITY); // good till Sunday
        monitor.register(endOf(MONDAY), 504L, 3, EQUITY);                    // good till Monday
        monitor.register(endOf(FRIDAY), 505L, 3, FUTURES);                   // another instrument

        assertThat(monitor.onInstrumentClosed(EQUITY)).isEqualTo(3);

        assertThat(cancelledOrders()).containsExactly(501L, 502L, 503L);
        assertThat(monitor.pendingCount()).as("Monday's order can still trade; the other instrument is open")
                .isEqualTo(2);
    }

    @Test
    @DisplayName("the next open is the special open on a day that has one")
    void theNextOpenIsTheSpecialOpenOnADayThatHasOne() {
        TradingCalendar lateOpen = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(LocalTime.of(11, 0), null)));
        TradingScheduler s = scheduler(at(FRIDAY, 16, 30), lateOpen);
        GtdExpiryMonitor monitor = monitor(at(FRIDAY, 16, 30), lateOpen);
        // Good till Monday 10:00: after the usual open, before Monday's late open at 11:00.
        monitor.register(instant(MONDAY, 10, 0).toEpochMilli(), 601L, 3, EQUITY);
        // Good till Monday 11:00:01: just after the late open.
        monitor.register(instant(MONDAY, 11, 0).toEpochMilli() + 1_000L, 602L, 3, EQUITY);

        assertThat(s.nextOpenMillis(EQUITY)).isEqualTo(instant(MONDAY, 11, 0).toEpochMilli());
        assertThat(monitor.onInstrumentClosed(EQUITY)).isEqualTo(1);

        assertThat(cancelledOrders()).as("it could not trade before its expiry").containsExactly(601L);
    }

    @Test
    @DisplayName("the scheduler itself expires no order the session layer does")
    void theSchedulerItselfExpiresNoOrderTheSessionLayerDoes() {
        // T-0242: the scheduler may run in a process that has no session layer. It sends the
        // transition to CLOSED and nothing else; no cancel comes from it.
        TradingScheduler s = scheduler(at(FRIDAY, 16, 30), TradingCalendar.WEEKDAYS);

        s.runEndOfDayReset();

        assertThat(cancelledOrders()).isEmpty();
    }

    // ---- the state the schedule gives (T-0242) ----

    @Test
    @DisplayName("the scheduled state follows each phase of the day")
    void theScheduledStateFollowsEachPhaseOfTheDay() {
        TradingCalendar usual = TradingCalendar.WEEKDAYS;

        assertThat(scheduledAt(MONDAY, 0, 0, usual)).isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 9, 29, usual)).as("before the open").isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 9, 30, usual)).as("at the open").isEqualTo(TradingState.CONTINUOUS);
        assertThat(scheduledAt(MONDAY, 12, 0, usual)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(scheduledAt(MONDAY, 15, 54, usual)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(scheduledAt(MONDAY, 15, 55, usual)).as("at the pre-close").isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(scheduledAt(MONDAY, 15, 59, usual)).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(scheduledAt(MONDAY, 16, 0, usual)).as("at the closing uncross").isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 16, 15, usual)).as("in the post-close").isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 16, 30, usual)).as("after the post-close end").isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 23, 59, usual)).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("the scheduled state is closed all day on a day that does not trade")
    void theScheduledStateIsClosedAllDayOnADayThatDoesNotTrade() {
        TradingCalendar mondayClosed = new InMemoryTradingCalendar(WEEK, Set.of(MONDAY), Map.of());

        assertThat(scheduledAt(LocalDate.of(2026, 1, 10), 12, 0, TradingCalendar.WEEKDAYS)).as("a Saturday")
                .isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 12, 0, mondayClosed)).as("a closed date").isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(TUESDAY, 12, 0, mondayClosed)).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("the scheduled state follows a special session")
    void theScheduledStateFollowsASpecialSession() {
        TradingCalendar special = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(LocalTime.of(11, 0), LocalTime.of(13, 0))));

        assertThat(scheduledAt(MONDAY, 10, 0, special)).as("before the late open").isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 11, 0, special)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(scheduledAt(MONDAY, 12, 55, special)).as("the moved pre-close")
                .isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(scheduledAt(MONDAY, 13, 0, special)).as("the early close").isEqualTo(TradingState.CLOSED);
        assertThat(scheduledAt(MONDAY, 15, 0, special)).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("at start each instrument is reconciled to its scheduled state with a marked transition")
    void atStartEachInstrumentIsReconciledToItsScheduledStateWithAMarkedTransition() {
        // 16:50 on Monday: the equity instrument has closed (16:00); the futures instrument is in
        // its closing auction call (16:45 to 17:00).
        TradingScheduler s = scheduler(at(MONDAY, 16, 50), TradingCalendar.WEEKDAYS);
        scheduler = s;
        s.setReconcileOnStart(true);

        s.start();

        List<MatchingCommand> sent = List.copyOf(transport.commands);
        assertThat(sent).hasSize(2).allMatch(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue()
                && c.minQuantity() == 1L);
        MatchingCommand equity = sent.stream().filter(c -> c.instrumentId() == EQUITY).findFirst().orElseThrow();
        assertThat(equity.quantity()).isEqualTo(TradingState.CLOSED.wireValue());
        MatchingCommand futures = sent.stream().filter(c -> c.instrumentId() == FUTURES).findFirst().orElseThrow();
        assertThat(futures.quantity()).isEqualTo(TradingState.CLOSING_AUCTION.wireValue());
        assertThat(futures.displayQuantity()).as("collecting").isEqualTo(AuctionSubPhase.COLLECTING.wireValue() + 1L);
        assertThat(futures.price()).as("the uncross deadline").isPositive();
    }

    @Test
    @DisplayName("at start nothing is reconciled unless it is switched on")
    void atStartNothingIsReconciledUnlessItIsSwitchedOn() {
        TradingScheduler s = scheduler(at(MONDAY, 16, 50), TradingCalendar.WEEKDAYS);
        scheduler = s;

        s.start();

        assertThat(transport.commands).isEmpty();
    }

    @Test
    @DisplayName("moving the clock reconciles nothing boundaries moved past are skipped")
    void movingTheClockReconcilesNothingBoundariesMovedPastAreSkipped() {
        ScaledVenueClock clock = new ScaledVenueClock(MONDAY.atTime(12, 0).atZone(NY).toInstant(),
                Instant.ofEpochMilli(System.currentTimeMillis()), 0.0);
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(), List.of(EQUITY),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(EQUITY, Schedule.equityDefaults()),
                NY, clock, null);
        scheduler = s;
        s.setReconcileOnStart(true);
        s.start();
        assertThat(transport.commands).as("reconciled once, at start").hasSize(1);

        // Past the close, on a stopped clock.
        clock.setTime(MONDAY.atTime(17, 0).atZone(NY).toInstant());
        LockSupport.parkNanos(300_000_000L);

        assertThat(transport.commands).as("no reconciliation and no boundary for the time skipped").hasSize(1);
    }

    // ---- the open is a marked transition (T-0244) ----

    @Test
    @DisplayName("the open is sent marked so that a closed instrument goes through pre open the close as the schedules")
    void theOpenIsSentMarkedSoThatAClosedInstrumentGoesThroughPreOpenTheCloseAsTheSchedules() {
        // Monday 09:29:59.8 on a running clock.
        ScaledVenueClock clock = new ScaledVenueClock(
                MONDAY.atTime(9, 29, 59, 800_000_000).atZone(NY).toInstant(),
                Instant.ofEpochMilli(System.currentTimeMillis()), 1.0);
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(), List.of(EQUITY),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(EQUITY, Schedule.equityDefaults()),
                NY, clock, null);
        scheduler = s;
        s.start();

        awaitTransitionTo(TradingState.CONTINUOUS);

        MatchingCommand open = transport.commands.stream()
                .filter(c -> c.quantity() == TradingState.CONTINUOUS.wireValue()).findFirst().orElseThrow();
        assertThat(open.minQuantity()).as("marked as a scheduled open").isEqualTo(2L);

        // The same day's pre-close is marked as a move of the schedule (T-0250).
        clock.setTime(MONDAY.atTime(15, 54, 59, 800_000_000).atZone(NY).toInstant());
        awaitTransitionTo(TradingState.PRE_CLOSE);
        MatchingCommand preClose = transport.commands.stream()
                .filter(c -> c.quantity() == TradingState.PRE_CLOSE.wireValue()).findFirst().orElseThrow();
        assertThat(preClose.minQuantity()).isEqualTo(TradingScheduler.SCHEDULED_MARKER);
    }

    // ---- the schedule does not move a halted instrument (T-0250) ----

    @Test
    @DisplayName("every boundary of the day is marked as the schedules and leaves a halt in the session cache")
    void everyBoundaryOfTheDayIsMarkedAsTheSchedulesAndLeavesAHaltInTheSessionCache() {
        // Monday 15:54:59.8 on a running clock; the instrument is halted.
        ScaledVenueClock clock = new ScaledVenueClock(
                MONDAY.atTime(15, 54, 59, 800_000_000).atZone(NY).toInstant(),
                Instant.ofEpochMilli(System.currentTimeMillis()), 1.0);
        SessionTradingStateCache cache = new SessionTradingStateCache();
        cache.setState(EQUITY, TradingState.HALTED);
        TradingScheduler s = new TradingScheduler(transport, cache, List.of(EQUITY),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(EQUITY, Schedule.equityDefaults()),
                NY, clock, null);
        scheduler = s;
        s.start();

        awaitTransitionTo(TradingState.CLOSING_AUCTION);
        clock.setTime(MONDAY.atTime(16, 29, 59, 800_000_000).atZone(NY).toInstant());
        awaitTransitionTo(TradingState.CLOSED);
        clock.setTime(TUESDAY.atTime(9, 29, 59, 800_000_000).atZone(NY).toInstant());
        awaitTransitionTo(TradingState.CONTINUOUS);

        assertThat(transport.commands).filteredOn(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue())
                .isNotEmpty()
                .allSatisfy(c -> assertThat(c.minQuantity()).as("transition to %s", c.quantity()).isPositive());
        assertThat(cache.getState(EQUITY)).as("the matching layer holds the halt; the cache keeps it")
                .isEqualTo(TradingState.HALTED);
    }

    @Test
    @DisplayName("the end of day reset leaves a halted or suspended instrument as it is")
    void theEndOfDayResetLeavesAHaltedOrSuspendedInstrumentAsItIs() {
        SessionTradingStateCache cache = new SessionTradingStateCache();
        cache.setState(EQUITY, TradingState.HALTED);
        cache.setState(FUTURES, TradingState.CLOSED);
        TradingScheduler s = new TradingScheduler(transport, cache, List.of(EQUITY, FUTURES),
                new OrderContextStore(), new DailyVolumeStore(),
                Map.of(EQUITY, Schedule.equityDefaults(), FUTURES, FUTURES_SCHEDULE), NY, at(MONDAY, 18, 0));

        s.runEndOfDayReset();

        assertThat(transport.commands).filteredOn(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue())
                .extracting(MatchingCommand::instrumentId).containsOnly(FUTURES);
        assertThat(cache.getState(EQUITY)).isEqualTo(TradingState.HALTED);
    }

    // ---- what is armed and what fired (ADR-040 rule 2.7) ----

    @Test
    @DisplayName("each boundary reports when it next fires and what it last did")
    void eachBoundaryReportsWhenItNextFiresAndWhatItLastDid() {
        // Monday 12:54:59.8 on a running clock, on a day that closes at 13:00.
        TradingCalendar earlyClose = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(null, LocalTime.of(13, 0))));
        ScaledVenueClock clock = new ScaledVenueClock(
                MONDAY.atTime(12, 54, 59, 800_000_000).atZone(NY).toInstant(),
                Instant.ofEpochMilli(System.currentTimeMillis()), 1.0);
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(), List.of(EQUITY),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(EQUITY, Schedule.equityDefaults()),
                NY, clock, null);
        scheduler = s;
        s.setTradingCalendar(earlyClose);
        s.setReconcileOnStart(true);
        s.start();

        Map<String, TimedTaskStatus> before = byName(s.timedTasks());
        assertThat(before.get("schedule/1/PRE_CLOSE").nextFiring()).isEqualTo(instant(MONDAY, 12, 55));
        assertThat(before.get("schedule/1/PRE_CLOSE").lastOutcome()).isEqualTo(TimedTaskStatus.NOT_YET);
        assertThat(before.get("schedule/1/OPEN").nextFiring()).isEqualTo(instant(TUESDAY, 9, 30));
        assertThat(before.get("schedule/1/RECONCILE_AT_START").lastOutcome())
                .isEqualTo("reconcile to CONTINUOUS sent");

        awaitTransitionTo(TradingState.CLOSING_AUCTION);

        Map<String, TimedTaskStatus> after = byName(s.timedTasks());
        TimedTaskStatus preClose = after.get("schedule/1/PRE_CLOSE");
        assertThat(preClose.lastFired()).isEqualTo(instant(MONDAY, 12, 55));
        assertThat(preClose.lastOutcome()).isEqualTo("fired");
        assertThat(preClose.nextFiring()).as("armed for the next trading day, at its usual time")
                .isEqualTo(instant(TUESDAY, 15, 55));
    }

    private static Map<String, TimedTaskStatus> byName(final List<TimedTaskStatus> tasks) {
        Map<String, TimedTaskStatus> byName = new java.util.HashMap<>();
        tasks.forEach(task -> byName.put(task.name(), task));
        return byName;
    }

    private TradingState scheduledAt(final LocalDate date, final int hour, final int minute,
            final TradingCalendar calendar) {
        return scheduler(at(date, hour, minute), calendar).scheduledState(EQUITY).state();
    }

    // ---- helpers ----

    private TradingScheduler scheduler(final Clock clock, final TradingCalendar calendar) {
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(),
                List.of(EQUITY, FUTURES), new OrderContextStore(), new DailyVolumeStore(),
                Map.of(EQUITY, Schedule.equityDefaults(), FUTURES, FUTURES_SCHEDULE), NY, clock);
        s.setTradingCalendar(calendar);
        return s;
    }

    /// An expiry monitor as the session layer wires it: its "next open" from the schedules and
    /// the calendar, with no trading scheduler in sight.
    private GtdExpiryMonitor monitor(final Clock clock, final TradingCalendar calendar) {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {transport};
        GtdExpiryMonitor monitor = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0, 0}),
                (sessionId, instrumentId, orderId) -> new MutableMatchingCommand()
                        .commandType(CommandType.CANCEL.wireValue())
                        .sessionId(sessionId).instrumentId(instrumentId).orderId(orderId),
                clock::millis);
        TradingSessions sessions = new TradingSessions(
                instrumentId -> instrumentId == FUTURES ? FUTURES_SCHEDULE : Schedule.equityDefaults(),
                NY, () -> calendar);
        monitor.setNextOpen(instrumentId -> sessions.nextOpenMillis(instrumentId, clock.instant()));
        return monitor;
    }

    private List<Long> cancelledOrders() {
        return transport.commands.stream()
                .filter(c -> c.commandType() == CommandType.CANCEL.wireValue())
                .map(MatchingCommand::orderId).toList();
    }

    private void awaitTransitionTo(final TradingState state) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            for (final MatchingCommand command : transport.commands) {
                if (command.commandType() == CommandType.STATE_TRANSITION.wireValue()
                        && command.quantity() == state.wireValue()) {
                    return;
                }
            }
            LockSupport.parkNanos(5_000_000L);
        }
        throw new AssertionError("no transition to " + state + " within five seconds; sent: " + transport.commands);
    }

    private static Clock at(final LocalDate date, final int hour, final int minute) {
        return Clock.fixed(instant(date, hour, minute), NY);
    }

    private static Instant instant(final LocalDate date, final int hour, final int minute) {
        return ZonedDateTime.of(date, LocalTime.of(hour, minute), NY).toInstant();
    }

    /// The end of `date` in the venue's zone: the expiry of an order good till that date.
    private static long endOf(final LocalDate date) {
        return date.plusDays(1).atStartOfDay(NY).toInstant().toEpochMilli();
    }

    private static final class RecordingTransport implements Transport<MatchingCommand, MatchingEvent> {
        private final ConcurrentLinkedQueue<MatchingCommand> commands = new ConcurrentLinkedQueue<>();

        @Override
        public boolean send(final MatchingCommand command) {
            commands.add(command);
            return true;
        }

        @Override
        public @Nullable MatchingEvent poll() {
            return null;
        }

        @Override
        public int drain(final Consumer<MatchingEvent> handler, final int limit) {
            return 0;
        }

        @Override
        public void close() {
        }
    }
}
