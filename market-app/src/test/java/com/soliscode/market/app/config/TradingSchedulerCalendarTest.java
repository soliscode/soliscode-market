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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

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
    void afterFridaysClose_everyBoundaryIsNextDueOnMonday() {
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
    void onATradingDay_aBoundaryStillAhead_isDueToday_andOnePassed_onTheNextTradingDay() {
        TradingScheduler s = scheduler(at(FRIDAY, 12, 0), TradingCalendar.WEEKDAYS);

        assertThat(s.nextFiring(EQUITY, Boundary.PRE_CLOSE, null)).isEqualTo(instant(FRIDAY, 15, 55));
        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).as("today's open has passed")
                .isEqualTo(instant(MONDAY, 9, 30));
    }

    @Test
    void aClosedDate_isSkippedLikeAWeekend() {
        TradingCalendar mondayClosed = new InMemoryTradingCalendar(WEEK, Set.of(MONDAY), Map.of());
        TradingScheduler s = scheduler(at(FRIDAY, 17, 0), mondayClosed);

        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).isEqualTo(instant(TUESDAY, 9, 30));
        assertThat(s.nextOpenMillis(EQUITY)).isEqualTo(instant(TUESDAY, 9, 30).toEpochMilli());
    }

    @Test
    void onADayThatDoesNotTrade_theScheduleFiresNothing() {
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
    void onADayWithAnEarlyClose_eachInstrumentsClosingBoundaries_moveWithItsOwnLeadAndTail() {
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
    void onADayWithALateClose_theClosingBoundariesMoveLater_andTheNextDayIsUsualAgain() {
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
    void anEarlyClose_firesTheClosingAuctionAtItsMovedTime() {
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
    void onADayWithALateOpen_theOpeningBoundariesMove_keepingTheOpeningAuctionsLength() {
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
    void onADayWithAnEarlyOpen_theOpenIsEarlier() {
        TradingCalendar earlyOpen = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(LocalTime.of(7, 0), null)));
        TradingScheduler s = scheduler(at(FRIDAY, 17, 0), earlyOpen);

        assertThat(s.nextFiring(EQUITY, Boundary.OPEN, null)).isEqualTo(instant(MONDAY, 7, 0));
        assertThat(s.nextOpenMillis(EQUITY)).isEqualTo(instant(MONDAY, 7, 0).toEpochMilli());
    }

    @Test
    void aSpecialSession_thatDoesNotFitAnInstrument_isRefusedWhenTheCalendarIsSet() {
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
    void atFridaysClose_anOrderGoodTillTheWeekend_expires_andOneGoodTillMonday_stays() {
        TradingScheduler s = scheduler(at(FRIDAY, 16, 30), TradingCalendar.WEEKDAYS);
        GtdExpiryMonitor monitor = monitor(s, at(FRIDAY, 16, 30));
        monitor.register(endOf(FRIDAY), 501L, 3, EQUITY);                    // good till Friday
        monitor.register(endOf(LocalDate.of(2026, 1, 10)), 502L, 3, EQUITY); // good till Saturday
        monitor.register(endOf(LocalDate.of(2026, 1, 11)), 503L, 3, EQUITY); // good till Sunday
        monitor.register(endOf(MONDAY), 504L, 3, EQUITY);                    // good till Monday

        assertThat(s.expireGoodTillDateAtClose(EQUITY)).isEqualTo(3);

        assertThat(cancelledOrders()).containsExactly(501L, 502L, 503L);
        assertThat(monitor.pendingCount()).as("Monday's order can still trade").isEqualTo(1);
    }

    @Test
    void theNextOpen_isTheSpecialOpen_onADayThatHasOne() {
        TradingCalendar lateOpen = new InMemoryTradingCalendar(WEEK, Set.of(),
                Map.of(MONDAY, new SpecialSession(LocalTime.of(11, 0), null)));
        TradingScheduler s = scheduler(at(FRIDAY, 16, 30), lateOpen);
        s.setTradingCalendar(lateOpen);
        GtdExpiryMonitor monitor = monitor(s, at(FRIDAY, 16, 30));
        // Good till Monday 10:00: after the usual open, before Monday's late open at 11:00.
        monitor.register(instant(MONDAY, 10, 0).toEpochMilli(), 601L, 3, EQUITY);
        // Good till Monday 11:00:01: just after the late open.
        monitor.register(instant(MONDAY, 11, 0).toEpochMilli() + 1_000L, 602L, 3, EQUITY);

        assertThat(s.nextOpenMillis(EQUITY)).isEqualTo(instant(MONDAY, 11, 0).toEpochMilli());
        assertThat(s.expireGoodTillDateAtClose(EQUITY)).isEqualTo(1);

        assertThat(cancelledOrders()).as("it could not trade before its expiry").containsExactly(601L);
    }

    // ---- helpers ----

    private TradingScheduler scheduler(final Clock clock, final TradingCalendar calendar) {
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(),
                List.of(EQUITY, FUTURES), new OrderContextStore(), new DailyVolumeStore(),
                Map.of(EQUITY, Schedule.equityDefaults(), FUTURES, FUTURES_SCHEDULE), NY, clock);
        s.setTradingCalendar(calendar);
        return s;
    }

    private GtdExpiryMonitor monitor(final TradingScheduler s, final Clock clock) {
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {transport};
        GtdExpiryMonitor monitor = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0, 0}),
                (sessionId, instrumentId, orderId) -> new MutableMatchingCommand()
                        .commandType(CommandType.CANCEL.wireValue())
                        .sessionId(sessionId).instrumentId(instrumentId).orderId(orderId),
                clock::millis);
        s.setGtdExpiryMonitor(monitor);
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
            for (MatchingCommand command : transport.commands) {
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
