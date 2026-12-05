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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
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
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.session.DailyVolumeStore;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0238 (ADR-040 decision 5) — the venue's end of day: what a run does, that it happens once
/// per business date, and its three triggers.
///
/// January 2026: Friday the 2nd, Monday the 5th, Tuesday the 6th. Two instruments: the equity
/// one ends its day at 16:30, the futures one at 17:10.
@Tag("unit")
class EndOfDayRunTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int EQUITY = 1;
    private static final int FUTURES = 2;
    private static final LocalDate FRIDAY = LocalDate.of(2026, 1, 2);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 1, 6);
    private static final LocalDate WEDNESDAY = LocalDate.of(2026, 1, 7);
    private static final LocalDate THURSDAY = LocalDate.of(2026, 1, 8);
    private static final Schedule FUTURES_SCHEDULE = new Schedule(
            LocalTime.of(8, 0), LocalTime.of(8, 5), LocalTime.of(16, 45), LocalTime.of(17, 0),
            LocalTime.of(17, 10), List.of());

    private final RecordingTransport transport = new RecordingTransport();
    private final DailyVolumeStore volumes = new DailyVolumeStore();
    private final EndOfDayLedger ledger = new EndOfDayLedger(null);
    private final List<LocalDate> settled = new ArrayList<>();
    private final AtomicReference<Instant> now = new AtomicReference<>(instant(MONDAY, 18, 0));
    private @Nullable EndOfDayRun endOfDay;

    @AfterEach
    void tearDown() {
        if (endOfDay != null) {
            endOfDay.stop();
        }
    }

    // ---- what a run does ----

    @Test
    @DisplayName("a run cancels day orders settles resets volumes and prepares the next day")
    void aRunCancelsDayOrdersSettlesResetsVolumesAndPreparesTheNextDay() {
        volumes.onFill(7, EQUITY, 100L, 1_000_000L);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        Result result = run.run(MONDAY, "operator", "test");

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.businessDate()).isEqualTo(MONDAY);
        assertThat(commandTypes()).as("the Day-order cancel, the end of the day (T-0247), then each closed "
                + "instrument to PRE_OPEN").containsExactly(CommandType.CANCEL_ALL_DAY.wireValue(),
                CommandType.EOD_CUT.wireValue(), CommandType.STATE_TRANSITION.wireValue(),
                CommandType.STATE_TRANSITION.wireValue());
        assertThat(transport.commands.peek().quantity()).as("for every instrument").isZero();
        assertThat(transport.commands).filteredOn(c -> c.commandType() == CommandType.EOD_CUT.wireValue())
                .singleElement().satisfies(c -> assertThat(c.price()).as("the business date")
                        .isEqualTo(20260105L));
        assertThat(preOpened()).containsExactly(EQUITY, FUTURES);
        assertThat(transport.commands).filteredOn(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue())
                .as("T-0250: marked as the schedule's move, which leaves a halted instrument halted")
                .allSatisfy(c -> assertThat(c.minQuantity()).isEqualTo(TradingScheduler.SCHEDULED_MARKER));
        assertThat(settled).containsExactly(MONDAY);
        assertThat(volumes.getOrCreate(7, EQUITY).dailyCumQty()).as("the daily volume is reset").isZero();
        assertThat(ledger.lastCompleted()).isEqualTo(MONDAY);
        assertThat(run.lastResult()).isEqualTo(result);
    }

    @Test
    @DisplayName("a run for a date already completed does nothing and says so")
    void aRunForADateAlreadyCompletedDoesNothingAndSaysSo() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.run(MONDAY, "operator", "first");
        transport.commands.clear();
        settled.clear();
        volumes.onFill(7, EQUITY, 50L, 500_000L);

        Result again = run.run(MONDAY, "operator", "second");
        Result earlier = run.run(FRIDAY, "operator", "an earlier date");

        assertThat(again.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
        assertThat(again.detail()).contains("2026-01-05");
        assertThat(earlier.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
        assertThat(transport.commands).isEmpty();
        assertThat(settled).isEmpty();
        assertThat(volumes.getOrCreate(7, EQUITY).dailyCumQty()).as("volume since the run is kept").isEqualTo(50L);
    }

    @Test
    @DisplayName("an instrument still in its session is not moved to pre open")
    void anInstrumentStillInItsSessionIsNotMovedToPreOpen() {
        // 16:40 on Monday: the equity instrument's day has ended, the futures one still trades.
        now.set(instant(MONDAY, 16, 40));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        run.run(MONDAY, "operator", "early");

        assertThat(preOpened()).containsExactly(EQUITY);
    }

    @Test
    @DisplayName("without settlement configured the run still cancels and resets")
    void withoutSettlementConfiguredTheRunStillCancelsAndResets() {
        volumes.onFill(7, EQUITY, 100L, 1_000_000L);
        EndOfDayRun run = new EndOfDayRun(transport, volumes, List.of(EQUITY, FUTURES), sessions(),
                clock(), ledger, null, Trigger.SCHEDULE);
        endOfDay = run;

        Result result = run.run(MONDAY, "operator", "test");

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.detail()).doesNotContain("settlement");
        assertThat(commandTypes()).startsWith(CommandType.CANCEL_ALL_DAY.wireValue());
        assertThat(volumes.getOrCreate(7, EQUITY).dailyCumQty()).isZero();
    }

    @Test
    @DisplayName("a run whose cancel is not taken fails and can be started again")
    void aRunWhoseCancelIsNotTakenFailsAndCanBeStartedAgain() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        transport.accept = false;

        Result failed = run.run(MONDAY, "operator", "queue full");

        assertThat(failed.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(ledger.lastCompleted()).as("not recorded as done").isNull();
        assertThat(settled).isEmpty();

        transport.accept = true;
        assertThat(run.run(MONDAY, "operator", "again").outcome()).isEqualTo(Outcome.COMPLETED);
    }

    @Test
    @DisplayName("a run whose settlement fails fails and is not recorded")
    void aRunWhoseSettlementFailsFailsAndIsNotRecorded() {
        EndOfDayRun run = new EndOfDayRun(transport, volumes, List.of(EQUITY), sessions(), clock(), ledger,
                date -> {
                    throw new IllegalStateException("disk full");
                }, Trigger.SCHEDULE);
        endOfDay = run;

        Result failed = run.run(MONDAY, "operator", "test");

        assertThat(failed.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(failed.detail()).contains("disk full");
        assertThat(ledger.lastCompleted()).isNull();
    }

    @Test
    @DisplayName("a run whose end-of-day marker is not taken fails")
    void aRunWhoseEndOfDayMarkerIsNotTakenFails() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        transport.remaining = 1;

        Result failed = run.run(MONDAY, "operator", "queue full");

        assertThat(failed.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(failed.detail()).isEqualTo("the end-of-day marker was not taken; try again");
        assertThat(settled).isEmpty();
        assertThat(ledger.lastCompleted()).isNull();
    }

    @Test
    @DisplayName("the RFQ engine is sent the end of the day after matching and a refusal fails the run")
    void theRfqEngineIsSentTheEndOfTheDayAfterMatchingAndARefusalFailsTheRun() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.setRfqCut(date -> false);

        Result failed = run.run(MONDAY, "operator", "rfq queue full");

        assertThat(failed.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(failed.detail()).isEqualTo("the RFQ end-of-day marker was not taken; try again");
        assertThat(settled).isEmpty();

        List<Long> rfqCuts = new ArrayList<>();
        run.setRfqCut(rfqCuts::add);
        assertThat(run.run(MONDAY, "operator", "again").outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(rfqCuts).containsExactly(20260105L);
    }

    @Test
    @DisplayName("an instrument whose pre-open is not taken is not counted")
    void anInstrumentWhosePreOpenIsNotTakenIsNotCounted() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        transport.remaining = 3;

        Result result = run.run(MONDAY, "operator", "queue fills");

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.detail()).endsWith(", 1 instrument(s) moved to PRE_OPEN");
        assertThat(preOpened()).containsExactly(EQUITY);
    }

    // ---- the schedule's trigger ----

    @Test
    @DisplayName("when an instruments day ends its day orders are cancelled and the run waits for the last instrument")
    void whenAnInstrumentsDayEndsItsDayOrdersAreCancelledAndTheRunWaitsForTheLastInstrument() {
        ledger.markCompleted(FRIDAY);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        // 16:30: the equity instrument's post-close ends.
        now.set(instant(MONDAY, 16, 30));
        run.onInstrumentClosed(EQUITY);

        assertThat(transport.commands).hasSize(1);
        MatchingCommand equityCancel = transport.commands.peek();
        assertThat(equityCancel.commandType()).isEqualTo(CommandType.CANCEL_ALL_DAY.wireValue());
        assertThat(equityCancel.instrumentId()).isEqualTo(EQUITY);
        assertThat(equityCancel.quantity()).as("that instrument only").isEqualTo(1L);
        assertThat(run.lastResult()).as("the futures instrument still trades").isNull();

        // 17:10: the futures instrument's post-close ends. That was the last one.
        now.set(instant(MONDAY, 17, 10));
        run.onInstrumentClosed(FUTURES);

        awaitResult(run);
        assertThat(run.lastResult().outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(run.lastResult().businessDate()).isEqualTo(MONDAY);
        assertThat(settled).containsExactly(MONDAY);
        assertThat(ledger.lastCompleted()).isEqualTo(MONDAY);
    }

    @Test
    @DisplayName("an instrument closed before its day has ended is not at its end of day")
    void anInstrumentClosedBeforeItsDayHasEndedIsNotAtItsEndOfDay() {
        ledger.markCompleted(FRIDAY);
        EndOfDayRun run = new EndOfDayRun(transport, volumes, List.of(EQUITY), sessions(), clock(), ledger,
                settled::add, Trigger.SCHEDULE);
        endOfDay = run;

        // An operator closes it at noon.
        now.set(instant(MONDAY, 12, 0));
        run.onInstrumentClosed(EQUITY);
        // The closing uncross at 16:00 leaves it CLOSED; its post-close ends at 16:30.
        now.set(instant(MONDAY, 16, 0));
        run.onInstrumentClosed(EQUITY);

        assertThat(transport.commands).isEmpty();
        assertThat(run.lastResult()).isNull();
    }

    @Test
    @DisplayName("a close inside a later session is not the end of an earlier day")
    void aCloseInsideALaterSessionIsNotTheEndOfAnEarlierDay() {
        // No end of day on record at all, and it is Tuesday 16:00: the closing uncross has left
        // the instrument CLOSED, half an hour before its day ends. The last day that ended is
        // Monday, but Tuesday's session has opened since: this close is Tuesday's.
        EndOfDayRun run = new EndOfDayRun(transport, volumes, List.of(EQUITY), sessions(), clock(), ledger,
                settled::add, Trigger.SCHEDULE);
        endOfDay = run;
        now.set(instant(TUESDAY, 16, 0));

        run.onInstrumentClosed(EQUITY);
        LockSupport.parkNanos(100_000_000L);

        assertThat(transport.commands).isEmpty();
        assertThat(run.lastResult()).isNull();

        // At 16:30 its day ends.
        now.set(instant(TUESDAY, 16, 30));
        run.onInstrumentClosed(EQUITY);
        awaitResult(run);
        assertThat(run.lastResult().businessDate()).isEqualTo(TUESDAY);
    }

    @Test
    @DisplayName("the same close reported twice starts one run")
    void theSameCloseReportedTwiceStartsOneRun() {
        ledger.markCompleted(FRIDAY);
        EndOfDayRun run = new EndOfDayRun(transport, volumes, List.of(EQUITY), sessions(), clock(), ledger,
                settled::add, Trigger.SCHEDULE);
        endOfDay = run;
        now.set(instant(MONDAY, 16, 30));

        run.onInstrumentClosed(EQUITY);
        awaitResult(run);
        run.onInstrumentClosed(EQUITY);
        LockSupport.parkNanos(100_000_000L);

        assertThat(settled).containsExactly(MONDAY);
    }

    @Test
    @DisplayName("with the manual trigger a close starts nothing")
    void withTheManualTriggerACloseStartsNothing() {
        ledger.markCompleted(FRIDAY);
        EndOfDayRun run = endOfDay(Trigger.MANUAL);
        now.set(instant(MONDAY, 17, 10));

        run.onInstrumentClosed(EQUITY);
        run.onInstrumentClosed(FUTURES);
        LockSupport.parkNanos(100_000_000L);

        assertThat(transport.commands).isEmpty();
        assertThat(run.lastResult()).isNull();
        assertThat(run.run(MONDAY, "operator", "by hand").outcome()).isEqualTo(Outcome.COMPLETED);
    }

    // ---- start-up ----

    @Test
    @DisplayName("at start up a missed end of day is run")
    void atStartUpAMissedEndOfDayIsRun() {
        ledger.markCompleted(FRIDAY);
        // Tuesday 10:00: Monday's end of day was missed.
        now.set(instant(TUESDAY, 10, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        Result caughtUp = run.catchUp();

        assertThat(caughtUp).isNotNull();
        assertThat(caughtUp.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(caughtUp.businessDate()).isEqualTo(MONDAY);
        assertThat(commandTypes()).as("mid-session: Day orders cancelled, the day's end marked, no instrument moved "
                + "to PRE_OPEN")
                .containsExactly(CommandType.CANCEL_ALL_DAY.wireValue(), CommandType.EOD_CUT.wireValue());
    }

    /// T-0254: every trading day the ledger is behind on is run, oldest first, each on its own.
    @Test
    @DisplayName("at start up several missed days are run in order each on its own")
    void atStartUpSeveralMissedDaysAreRunInOrderEachOnItsOwn() {
        ledger.markCompleted(FRIDAY);
        // Thursday 10:00: Monday's, Tuesday's and Wednesday's ends of day were missed.
        now.set(instant(THURSDAY, 10, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        assertThat(run.tradingDaysBehind(now.get())).isEqualTo(3);
        assertThat(run.timedTask().lastOutcome())
                .isEqualTo(TimedTaskStatus.NOT_YET + "; behind: 3 trading day(s) not run");

        Result last = run.catchUp();

        assertThat(last).isNotNull();
        assertThat(last.businessDate()).isEqualTo(WEDNESDAY);
        assertThat(settled).containsExactly(MONDAY, TUESDAY, WEDNESDAY);
        assertThat(ledger.lastCompleted()).isEqualTo(WEDNESDAY);
        assertThat(run.tradingDaysBehind(now.get())).isZero();
        assertThat(run.timedTask().lastOutcome()).endsWith("; up to date");
    }

    /// T-0254: a day that fails stops the catch-up; the days after it wait for the next trigger.
    @Test
    @DisplayName("a failing day stops the catch up and the next trigger resumes there")
    void aFailingDayStopsTheCatchUpAndTheNextTriggerResumesThere() {
        ledger.markCompleted(FRIDAY);
        now.set(instant(THURSDAY, 10, 0));
        boolean[] failTuesday = {true};
        EndOfDayRun run = new EndOfDayRun(transport, volumes, List.of(EQUITY, FUTURES), sessions(), clock(), ledger,
                date -> {
                    if (failTuesday[0] && date.equals(TUESDAY)) {
                        throw new IllegalStateException("disk full");
                    }
                    settled.add(date);
                }, Trigger.SCHEDULE);
        endOfDay = run;

        List<Result> first = run.catchUpTo(WEDNESDAY, "start-up", "test");

        assertThat(first).extracting(Result::outcome).containsExactly(Outcome.COMPLETED, Outcome.FAILED);
        assertThat(ledger.lastCompleted()).isEqualTo(MONDAY);
        failTuesday[0] = false;
        assertThat(run.catchUpTo(WEDNESDAY, "start-up", "again")).extracting(Result::businessDate)
                .containsExactly(TUESDAY, WEDNESDAY);
        assertThat(settled).containsExactly(MONDAY, TUESDAY, WEDNESDAY);
    }

    /// T-0254: the schedule's trigger runs a day missed while the venue ran before the day that
    /// just ended.
    @Test
    @DisplayName("the schedules trigger catches up a day missed while the venue ran")
    void theSchedulesTriggerCatchesUpADayMissedWhileTheVenueRan() {
        ledger.markCompleted(FRIDAY);
        // Tuesday 18:00: Monday's end of day did not run; Tuesday's day has just ended.
        now.set(instant(TUESDAY, 18, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        run.onInstrumentClosed(EQUITY);
        run.onInstrumentClosed(FUTURES);
        awaitCompleted(TUESDAY);

        assertThat(settled).containsExactly(MONDAY, TUESDAY);
    }

    @Test
    @DisplayName("at start up with the last day completed nothing is run")
    void atStartUpWithTheLastDayCompletedNothingIsRun() {
        ledger.markCompleted(MONDAY);
        now.set(instant(TUESDAY, 10, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        assertThat(run.catchUp()).isNull();
        assertThat(transport.commands).isEmpty();
    }

    @Test
    @DisplayName("at start up a venue with no record starts from the last day that ended and runs nothing")
    void atStartUpAVenueWithNoRecordStartsFromTheLastDayThatEndedAndRunsNothing() {
        now.set(instant(TUESDAY, 10, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        assertThat(run.catchUp()).isNull();

        assertThat(transport.commands).isEmpty();
        assertThat(ledger.lastCompleted()).isEqualTo(MONDAY);
    }

    @Test
    @DisplayName("at start up a venue with no record started after the close runs the day that just ended")
    void atStartUpAVenueWithNoRecordStartedAfterTheCloseRunsTheDayThatJustEnded() {
        // Monday 18:00: both instruments' days have ended.
        now.set(instant(MONDAY, 18, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        Result result = run.catchUp();

        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.businessDate()).isEqualTo(MONDAY);
        assertThat(preOpened()).containsExactly(EQUITY, FUTURES);
        assertThat(run.catchUp()).as("once").isNull();
    }

    @Test
    @DisplayName("the last day that ended is the one every instrument has finished")
    void theLastDayThatEndedIsTheOneEveryInstrumentHasFinished() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        // 16:40 on Monday: the futures instrument has not finished Monday.
        assertThat(run.lastDayEnded(instant(MONDAY, 16, 40))).isEqualTo(FRIDAY);
        assertThat(run.lastDayEnded(instant(MONDAY, 17, 10))).isEqualTo(MONDAY);
        // Over the weekend it is still Friday.
        assertThat(run.lastDayEnded(instant(LocalDate.of(2026, 1, 4), 12, 0))).isEqualTo(FRIDAY);
        now.set(instant(MONDAY, 12, 0));
        assertThat(run.defaultBusinessDate()).isEqualTo(FRIDAY);
    }

    // ---- what it says about itself ----

    @Test
    @DisplayName("the run is a timed task that says what it last did")
    void theRunIsATimedTaskThatSaysWhatItLastDid() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        assertThat(run.timedTask().name()).isEqualTo("end-of-day/run/SCHEDULE/last-completed-none");
        assertThat(run.timedTask().lastOutcome()).isEqualTo(TimedTaskStatus.NOT_YET);

        run.run(MONDAY, "operator", "test");

        TimedTaskStatus status = run.timedTask();
        assertThat(status.name()).isEqualTo("end-of-day/run/SCHEDULE/last-completed-2026-01-05");
        assertThat(status.lastFired()).isEqualTo(now.get());
        assertThat(status.lastOutcome()).startsWith("COMPLETED for 2026-01-05");
    }

    @Test
    @DisplayName("T-0522: a gateway other than gateway 1 sends nothing: its triggers do nothing, an operator's run is "
            + "refused, and at gateway 1's cut it resets its daily volumes and records the date, once")
    void aFollowerRunsOnlyTheLocalStepsAtTheCut() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.follow();
        assertThat(run.isFollower()).isTrue();
        volumes.onFill(1, EQUITY, 100L, 1_000L);

        assertThat(run.catchUp()).isNull();
        assertThat(run.onAdminCutCheck()).isNull();
        run.onInstrumentClosed(EQUITY);
        assertThat(run.run(LocalDate.of(2026, 1, 5), "ops", "test").outcome()).isEqualTo(Outcome.FAILED);
        assertThat(transport.commands).as("a follower sends no command").isEmpty();
        assertThat(volumes.getOrCreate(1, EQUITY).dailyCumQty()).isEqualTo(100L);

        run.onCut(LocalDate.of(2026, 1, 5));
        assertThat(volumes.getOrCreate(1, EQUITY).dailyCumQty()).as("reset at the cut").isZero();
        assertThat(ledger.isCompleted(LocalDate.of(2026, 1, 5))).isTrue();
        volumes.onFill(1, EQUITY, 7L, 70L);
        run.onCut(LocalDate.of(2026, 1, 5));
        assertThat(volumes.getOrCreate(1, EQUITY).dailyCumQty()).as("the same cut seen again changes nothing")
                .isEqualTo(7L);

        EndOfDayRun gatewayOne = endOfDay(Trigger.SCHEDULE);
        gatewayOne.onCut(LocalDate.of(2026, 1, 6));
        assertThat(volumes.getOrCreate(1, EQUITY).dailyCumQty()).as("gateway 1's run resets; its cut does nothing")
                .isEqualTo(7L);
    }

    // ---- helpers ----

    private EndOfDayRun endOfDay(final Trigger trigger) {
        EndOfDayRun run = new EndOfDayRun(transport, volumes, List.of(EQUITY, FUTURES), sessions(), clock(),
                ledger, settled::add, trigger);
        endOfDay = run;
        return run;
    }

    private static TradingSessions sessions() {
        return new TradingSessions(
                instrumentId -> instrumentId == FUTURES ? FUTURES_SCHEDULE : Schedule.equityDefaults(),
                NY, () -> TradingCalendar.WEEKDAYS);
    }

    private VenueClock clock() {
        return VenueClock.of(new Clock() {
            @Override
            public ZoneId getZone() {
                return NY;
            }

            @Override
            public Clock withZone(final ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        });
    }

    private List<Integer> commandTypes() {
        return transport.commands.stream().map(MatchingCommand::commandType).toList();
    }

    private List<Integer> preOpened() {
        return transport.commands.stream()
                .filter(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue()
                        && c.quantity() == TradingState.PRE_OPEN.wireValue())
                .map(MatchingCommand::instrumentId).toList();
    }

    private static void awaitResult(final EndOfDayRun run) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (run.lastResult() == null) {
            assertThat(System.nanoTime()).as("the scheduled run finishes").isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private void awaitCompleted(final LocalDate date) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!date.equals(ledger.lastCompleted())) {
            assertThat(System.nanoTime()).as("the end of day of %s completes", date).isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private static Instant instant(final LocalDate date, final int hour, final int minute) {
        return ZonedDateTime.of(date, LocalTime.of(hour, minute), NY).toInstant();
    }

    private static final class RecordingTransport implements Transport<MatchingCommand, MatchingEvent> {
        private final ConcurrentLinkedQueue<MatchingCommand> commands = new ConcurrentLinkedQueue<>();
        private volatile boolean accept = true;
        /// How many more commands are taken.
        private volatile int remaining = Integer.MAX_VALUE;

        @Override
        public boolean send(final MatchingCommand command) {
            boolean taken = accept && remaining > 0;
            if (taken) {
                remaining--;
                commands.add(command);
            }
            return taken;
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
