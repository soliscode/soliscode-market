/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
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

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.EndOfDayRun.Outcome;
import com.soliscode.market.app.config.EndOfDayRun.Result;
import com.soliscode.market.app.config.EndOfDayRun.Trigger;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.GtdExpiryMonitor;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionDispatcher;
import com.soliscode.market.session.SessionTradingStateCache;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

/// T-0256 — continuous trading: an instrument in [ScheduleMode#CONTINUOUS] has no schedule. It
/// is `CONTINUOUS` at every moment, no boundary of it is armed, it never takes part in an end of
/// day started by the schedule or at start-up, and none of its good-till-date orders expires at a
/// close.
///
/// January 2026, New York: Saturday the 10th, Monday the 12th. The equity instrument follows the
/// default daily schedule (16:30 post-close end); the continuous one has none.
@Tag("unit")
class ContinuousTradingModeTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int EQUITY = 1;
    private static final int CONTINUOUS = 2;
    private static final LocalDate SATURDAY = LocalDate.of(2026, 1, 10);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 12);

    private final RecordingTransport transport = new RecordingTransport();
    private @Nullable TradingScheduler scheduler;
    private @Nullable EndOfDayRun endOfDay;

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.stop();
        }
        if (endOfDay != null) {
            endOfDay.stop();
        }
    }

    // ---- the setting ----

    @Test
    @DisplayName("the venues mode applies to every instrument that sets none of its own")
    void theVenuesModeAppliesToEveryInstrumentThatSetsNoneOfItsOwn() {
        assertThat(ScheduleMode.continuousInstruments(schedule("CONTINUOUS"),
                instruments(instrument(EQUITY, "DAILY"), instrument(CONTINUOUS, null))))
                .containsExactly(CONTINUOUS);
        assertThat(ScheduleMode.continuousInstruments(schedule(null),
                instruments(instrument(EQUITY, null), instrument(CONTINUOUS, "continuous"))))
                .as("daily by default; the value is read whatever its case").containsExactly(CONTINUOUS);
        assertThat(ScheduleMode.continuousInstruments(schedule(" "), instruments(instrument(EQUITY, null))))
                .as("blank is unset").isEmpty();
    }

    @Test
    @DisplayName("an unknown mode is refused naming its key")
    void anUnknownModeIsRefusedNamingItsKey() {
        assertThatThrownBy(() -> ScheduleMode.continuousInstruments(schedule("ALWAYS"), instruments()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.trading-schedule.mode")
                .hasMessageContaining("ALWAYS");
        assertThatThrownBy(() -> ScheduleMode.continuousInstruments(schedule(null),
                instruments(instrument(CONTINUOUS, "24x7"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.instruments[I2].schedule-mode")
                .hasMessageContaining("24x7");
    }

    // ---- the sessions view ----

    @Test
    @DisplayName("a continuous instrument is continuous at every moment never opens and no day of it ends")
    void aContinuousInstrumentIsContinuousAtEveryMomentNeverOpensAndNoDayOfItEnds() {
        TradingSessions sessions = sessions();
        for (final Instant at : List.of(instant(SATURDAY, 3, 0), instant(MONDAY, 0, 0), instant(MONDAY, 15, 57),
                instant(MONDAY, 16, 0), instant(MONDAY, 23, 59))) {
            assertThat(sessions.stateAt(CONTINUOUS, at).state()).as("at %s", at).isEqualTo(TradingState.CONTINUOUS);
        }
        assertThat(sessions.stateAt(EQUITY, instant(MONDAY, 17, 0)).state()).isEqualTo(TradingState.CLOSED);
        assertThat(sessions.nextOpenMillis(CONTINUOUS, instant(MONDAY, 17, 0))).isEqualTo(Long.MAX_VALUE);
        assertThat(sessions.lastSessionEnded(CONTINUOUS, instant(MONDAY, 17, 0))).isNull();
        assertThat(sessions.lastSessionEnded(EQUITY, instant(MONDAY, 17, 0))).isEqualTo(MONDAY);
    }

    // ---- the trading scheduler ----

    @Test
    @DisplayName("no boundary of a continuous instrument is armed or reported")
    void noBoundaryOfAContinuousInstrumentIsArmedOrReported() {
        TradingScheduler s = scheduler(at(MONDAY, 12, 0));
        s.setContinuousInstruments(Set.of(CONTINUOUS));

        s.start();

        assertThat(s.scheduledTaskCount()).as("the equity instrument's five daily boundaries only").isEqualTo(5);
        assertThat(s.timedTasks()).extracting(TimedTaskStatus::name)
                .filteredOn(name -> name.startsWith("schedule/" + CONTINUOUS + "/"))
                .as("the continuous instrument's start-up reconciliation only")
                .containsExactly("schedule/" + CONTINUOUS + "/RECONCILE_AT_START");
    }

    @Test
    @DisplayName("at start a continuous instrument is put in continuous even on a saturday night with reconcile off")
    void atStartAContinuousInstrumentIsPutInContinuousEvenOnASaturdayNightWithReconcileOff() {
        TradingScheduler s = scheduler(at(SATURDAY, 23, 0));
        s.setContinuousInstruments(Set.of(CONTINUOUS));

        s.start();

        List<MatchingCommand> sent = List.copyOf(transport.commands);
        assertThat(sent).as("the continuous instrument only: the daily one is left to its schedule").hasSize(1);
        MatchingCommand reconcile = sent.get(0);
        assertThat(reconcile.instrumentId()).isEqualTo(CONTINUOUS);
        assertThat(reconcile.commandType()).isEqualTo(CommandType.STATE_TRANSITION.wireValue());
        assertThat(reconcile.quantity()).isEqualTo(TradingState.CONTINUOUS.wireValue());
        assertThat(reconcile.minQuantity()).as("marked as a reconciliation: an operator's halt stays").isEqualTo(1L);
    }

    @Test
    @DisplayName("at start with reconcile on each instrument goes to its own state")
    void atStartWithReconcileOnEachInstrumentGoesToItsOwnState() {
        TradingScheduler s = scheduler(at(SATURDAY, 23, 0));
        s.setContinuousInstruments(Set.of(CONTINUOUS));
        s.setReconcileOnStart(true);

        s.start();

        assertThat(transport.commands).extracting(MatchingCommand::instrumentId, MatchingCommand::quantity)
                .containsExactlyInAnyOrder(
                        tuple(EQUITY, (long) TradingState.CLOSED.wireValue()),
                        tuple(CONTINUOUS, (long) TradingState.CONTINUOUS.wireValue()));
    }

    @Test
    @DisplayName("a venue with a continuous instrument opens the market at start one without does not")
    void aVenueWithAContinuousInstrumentOpensTheMarketAtStartOneWithoutDoesNot() {
        MarketStateManager market = new MarketStateManager();
        TradingScheduler daily = scheduler(at(SATURDAY, 23, 0));
        daily.setLocalMarketState(market);
        daily.start();
        daily.stop();
        assertThat(market.isOpen()).isFalse();

        TradingScheduler s = scheduler(at(SATURDAY, 23, 0));
        s.setLocalMarketState(market);
        s.setContinuousInstruments(Set.of(CONTINUOUS));
        s.start();

        assertThat(market.isOpen()).isTrue();
    }

    // ---- the end of day ----

    @Test
    @DisplayName("a venue all continuous has no end of day at start up or by the schedule")
    void aVenueAllContinuousHasNoEndOfDayAtStartUpOrByTheSchedule() {
        EndOfDayLedger ledger = new EndOfDayLedger(null);
        ledger.markCompleted(LocalDate.of(2026, 1, 2));
        EndOfDayRun run = endOfDay(List.of(CONTINUOUS), instant(MONDAY, 23, 0), ledger);

        assertThat(run.catchUp()).as("however many days have gone by").isNull();
        run.onInstrumentClosed(CONTINUOUS);

        assertThat(transport.commands).isEmpty();
        assertThat(ledger.lastCompleted()).isEqualTo(LocalDate.of(2026, 1, 2));
    }

    @Test
    @DisplayName("an operators end of day in a venue all continuous is for the calendar date and leaves the "
            + "instruments trading")
    void anOperatorsEndOfDayInAVenueAllContinuousIsForTheCalendarDateAndLeavesTheInstrumentsTrading() {
        EndOfDayRun run = endOfDay(List.of(CONTINUOUS), instant(SATURDAY, 2, 30), new EndOfDayLedger(null));

        assertThat(run.defaultBusinessDate()).isEqualTo(SATURDAY);
        Result result = run.run(run.defaultBusinessDate(), "operator", "test");

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(transport.commands).extracting(MatchingCommand::commandType)
                .as("the Day-order cancel, the day's end marked (T-0247), and no instrument moved to PRE_OPEN")
                .containsExactly(CommandType.CANCEL_ALL_DAY.wireValue(), CommandType.EOD_CUT.wireValue());
    }

    @Test
    @DisplayName("in a mixed venue the scheduled end of day waits on the daily instruments only")
    void inAMixedVenueTheScheduledEndOfDayWaitsOnTheDailyInstrumentsOnly() {
        EndOfDayRun run = endOfDay(List.of(EQUITY, CONTINUOUS), instant(MONDAY, 17, 0), new EndOfDayLedger(null));

        run.onInstrumentClosed(EQUITY);
        awaitResult(run);

        Result result = run.lastResult();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.businessDate()).isEqualTo(MONDAY);
        assertThat(transport.commands).filteredOn(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue())
                .extracting(MatchingCommand::instrumentId).as("the daily instrument only goes to PRE_OPEN")
                .containsExactly(EQUITY);
    }

    @Test
    @DisplayName("in a mixed venue started after the close the day that ended is closed out")
    void inAMixedVenueStartedAfterTheCloseTheDayThatEndedIsClosedOut() {
        EndOfDayRun run = endOfDay(List.of(EQUITY, CONTINUOUS), instant(MONDAY, 17, 0), new EndOfDayLedger(null));

        Result result = run.catchUp();

        assertThat(result).isNotNull();
        assertThat(result.businessDate()).isEqualTo(MONDAY);
    }

    // ---- good-till-date orders ----

    @Test
    @DisplayName("a continuous instrument closed by an operator expires no order at the close")
    void aContinuousInstrumentClosedByAnOperatorExpiresNoOrderAtTheClose() {
        TradingSessions sessions = sessions();
        Clock clock = at(MONDAY, 17, 0);
        @SuppressWarnings("unchecked")
        Transport<MatchingCommand, MatchingEvent>[] shards = new Transport[] {transport};
        GtdExpiryMonitor monitor = new GtdExpiryMonitor(new SessionDispatcher(shards, new int[] {0, 0, 0}),
                (sessionId, instrumentId, orderId) -> new MutableMatchingCommand()
                        .commandType(CommandType.CANCEL.wireValue())
                        .sessionId(sessionId).instrumentId(instrumentId).orderId(orderId),
                clock::millis);
        // As SessionConfiguration wires it.
        monitor.setNextOpen(instrumentId -> sessions.isContinuous(instrumentId) ? Long.MIN_VALUE
                : sessions.nextOpenMillis(instrumentId, clock.instant()));
        long tonight = instant(MONDAY, 20, 0).toEpochMilli();
        monitor.register(tonight, 11L, 3, CONTINUOUS);
        monitor.register(tonight, 12L, 3, EQUITY);

        assertThat(monitor.onInstrumentClosed(CONTINUOUS)).isZero();
        assertThat(monitor.onInstrumentClosed(EQUITY)).as("the daily one's order is due before its next open")
                .isEqualTo(1);
        assertThat(monitor.pendingCount()).as("the continuous one's waits for its own expiry time").isEqualTo(1);
    }

    // ---- helpers ----

    private TradingScheduler scheduler(final Clock clock) {
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(),
                List.of(EQUITY, CONTINUOUS), new OrderContextStore(), new DailyVolumeStore(),
                Map.of(EQUITY, Schedule.equityDefaults(), CONTINUOUS, Schedule.equityDefaults()), NY, clock);
        s.setTradingCalendar(TradingCalendar.WEEKDAYS);
        scheduler = s;
        return s;
    }

    private EndOfDayRun endOfDay(final List<Integer> instrumentIds, final Instant now, final EndOfDayLedger ledger) {
        EndOfDayRun run = new EndOfDayRun(transport, new DailyVolumeStore(), instrumentIds, sessions(),
                VenueClock.of(Clock.fixed(now, NY)), ledger, null, Trigger.SCHEDULE);
        endOfDay = run;
        return run;
    }

    private static TradingSessions sessions() {
        return new TradingSessions(instrumentId -> Schedule.equityDefaults(), NY, () -> TradingCalendar.WEEKDAYS,
                instrumentId -> instrumentId == CONTINUOUS);
    }

    private static TradingScheduleProperties schedule(final @Nullable String mode) {
        return new TradingScheduleProperties("America/New_York", null, null, null, null, null, null, null, null,
                mode);
    }

    private static InstrumentsProperties instruments(final InstrumentConfig... configs) {
        return new InstrumentsProperties(List.of(configs));
    }

    private static InstrumentConfig instrument(final int id, final @Nullable String mode) {
        return new InstrumentConfig(id, "I" + id, 1, null, null, null, null, null, null, null, 0, null, null, null,
                null, null, mode);
    }

    private static void awaitResult(final EndOfDayRun run) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (run.lastResult() == null) {
            assertThat(System.nanoTime()).as("the scheduled run finishes").isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private static Clock at(final LocalDate date, final int hour, final int minute) {
        return Clock.fixed(instant(date, hour, minute), NY);
    }

    private static Instant instant(final LocalDate date, final int hour, final int minute) {
        return ZonedDateTime.of(date, LocalTime.of(hour, minute), NY).toInstant();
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
