/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.EndOfDayRun.Outcome;
import com.soliscode.market.app.config.EndOfDayRun.Result;
import com.soliscode.market.app.config.EndOfDayRun.Trigger;
import com.soliscode.market.app.config.FakeShards.FakeSettlement;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0523 (ADR 061, section 3) — the venue's end of day without a saved date: a run closes a date in
/// every shard with one `CLOSE_DAY`, which the shards decide; what every shard has closed is settled
/// from settlement's own files; RFQ cuts go out in date order; and the triggers.
///
/// January 2026: Friday the 2nd, Monday the 5th, Tuesday the 6th. Two instruments: the equity one ends
/// its day at 16:30, the futures one at 17:10.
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

    private final AtomicReference<Instant> now = new AtomicReference<>(instant(MONDAY, 18, 0));
    private final FakeSettlement settlement = new FakeSettlement();
    private final List<Long> rfqCuts = new ArrayList<>();
    private ShardDays days = new ShardDays(1);
    private FakeShards shards = new FakeShards(days);
    private @Nullable EndOfDayRun endOfDay;

    @AfterEach
    void tearDown() {
        if (endOfDay != null) {
            endOfDay.stop();
        }
    }

    // ---- closing a date ----

    @Test
    @DisplayName("a run closes the date in every shard settles it and prepares the next day")
    void aRunClosesTheDateSettlesItAndPreparesTheNextDay() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        Result result = run.run(MONDAY, "operator", "test");

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).singleElement().satisfies(c -> {
            assertThat(c.price()).as("the business date").isEqualTo(20260105L);
            assertThat(c.quantity()).as("not a start").isZero();
            assertThat(c.instrumentId()).isEqualTo(-1);
            assertThat(c.orderId()).as("a venue command id").isPositive();
        });
        assertThat(shards.ofType(CommandType.CANCEL_ALL_DAY)).as("the shard cancels; no separate cancel").isEmpty();
        assertThat(preOpened()).containsExactly(EQUITY, FUTURES);
        assertThat(shards.ofType(CommandType.STATE_TRANSITION))
                .as("T-0250: marked as the schedule's move, which leaves a halted instrument halted")
                .allSatisfy(c -> assertThat(c.minQuantity()).isEqualTo(TradingScheduler.SCHEDULED_MARKER));
        assertThat(settlement.settled).containsExactly(MONDAY);
        assertThat(run.lastResult()).isEqualTo(result);
    }

    @Test
    @DisplayName("a run for a date every shard has closed changes nothing and says so")
    void aRunForADateEveryShardHasClosedChangesNothing() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.run(MONDAY, "operator", "first");
        shards.commands.clear();
        settlement.settled.clear();

        Result again = run.run(MONDAY, "operator", "second");
        Result earlier = run.run(FRIDAY, "operator", "an earlier date");

        assertThat(again.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
        assertThat(earlier.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
        assertThat(shards.ofType(CommandType.STATE_TRANSITION)).as("no instrument moved").isEmpty();
        assertThat(settlement.settled).as("nothing settled twice").isEmpty();
        assertThat(shards.closedDate(0)).isEqualTo(20260105L);
    }

    @Test
    @DisplayName("an instrument still in its session is not moved to pre open")
    void anInstrumentStillInItsSessionIsNotMovedToPreOpen() {
        now.set(instant(MONDAY, 16, 40));
        endOfDay(Trigger.SCHEDULE).run(MONDAY, "operator", "early");
        assertThat(preOpened()).containsExactly(EQUITY);
    }

    @Test
    @DisplayName("without settlement configured the run still closes")
    void withoutSettlementConfiguredTheRunStillCloses() {
        EndOfDayRun run = new EndOfDayRun(shards, VenueCommandSender.direct(shards, 1L), days,
                List.of(EQUITY, FUTURES), sessions(), clock(), null, Trigger.SCHEDULE, null, Duration.ofSeconds(1));
        endOfDay = run;
        assertThat(run.run(MONDAY, "operator", "test").outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(shards.closedDate(0)).isEqualTo(20260105L);
    }

    @Test
    @DisplayName("a close that is not taken fails and can be started again")
    void aCloseThatIsNotTakenFails() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        shards.accept = false;
        assertThat(run.run(MONDAY, "operator", "test").outcome()).isEqualTo(Outcome.FAILED);
        shards.accept = true;
        assertThat(run.run(MONDAY, "operator", "again").outcome()).isEqualTo(Outcome.COMPLETED);
    }

    @Test
    @DisplayName("a failed settlement is retried by the next trigger with no close that changes anything")
    void aFailedSettlementIsRetriedByTheNextTrigger() {
        EndOfDayRun run = endOfDay(Trigger.ADMIN_CUT, LocalTime.of(17, 30));
        settlement.failing.add(MONDAY);

        Result first = run.run(MONDAY, "operator", "test");
        assertThat(first.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(first.detail()).contains("settlement failed for 2026-01-05");
        assertThat(shards.closedDate(0)).as("the shard closed it all the same").isEqualTo(20260105L);

        settlement.failing.clear();
        shards.commands.clear();
        assertThat(run.onAdminCutCheck()).as("the trigger settles what is owed and answers nothing").isNull();
        assertThat(settlement.settled).containsExactly(MONDAY);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).as("no close for a date every shard has closed").isEmpty();
    }

    @Test
    @DisplayName("an operator's run for a closed date settles what is owed")
    void anOperatorsRunForAClosedDateSettlesWhatIsOwed() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        settlement.failing.add(MONDAY);
        run.run(MONDAY, "operator", "test");
        settlement.failing.clear();

        Result again = run.run(MONDAY, "operator", "again");
        assertThat(again.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
        assertThat(settlement.settled).containsExactly(MONDAY);
    }

    @Test
    @DisplayName("a failing date holds back the next dates' settlement but not their close")
    void aFailingDateHoldsBackTheNextDatesSettlementButNotTheirClose() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.run(FRIDAY, "operator", "friday");
        settlement.failing.add(MONDAY);
        now.set(instant(MONDAY, 18, 0));
        run.run(MONDAY, "operator", "monday");
        now.set(instant(TUESDAY, 18, 0));
        Result tuesday = run.run(TUESDAY, "operator", "tuesday");

        assertThat(tuesday.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(shards.closedDate(0)).as("Tuesday is closed").isEqualTo(20260106L);
        assertThat(settlement.files).as("Tuesday waits behind Monday").containsExactly(FRIDAY);

        settlement.failing.clear();
        run.run(TUESDAY, "operator", "again");
        assertThat(settlement.settled).containsExactly(FRIDAY, MONDAY, TUESDAY);
    }

    @Test
    @DisplayName("a shard that missed dates closes them in one record and each date is settled oldest first")
    void aShardThatMissedDatesClosesThemInOneRecord() {
        shards.closedBefore(0, FRIDAY);
        settlement.files.add(FRIDAY);
        now.set(instant(THURSDAY, 18, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        Result result = run.run(THURSDAY, "operator", "back after days");

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).as("one command").hasSize(1);
        assertThat(settlement.settled).containsExactly(MONDAY, TUESDAY, WEDNESDAY, THURSDAY);
    }

    @Test
    @DisplayName("a venue's first close settles its own date alone")
    void aVenuesFirstCloseSettlesItsOwnDateAlone() {
        now.set(instant(THURSDAY, 18, 0));
        endOfDay(Trigger.SCHEDULE).run(THURSDAY, "operator", "first ever");
        assertThat(settlement.settled).containsExactly(THURSDAY);
    }

    @Test
    @DisplayName("a shard that does not answer leaves the run waiting and the rest follows when it does")
    void aShardThatDoesNotAnswerLeavesTheRunWaiting() {
        days = new ShardDays(2);
        shards = new FakeShards(days);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        shards.down(1);

        Result result = run.run(MONDAY, "operator", "test");
        assertThat(result.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(result.detail()).contains("shard(s) 1");
        assertThat(run.run(MONDAY, "operator", "again").outcome()).as("not sent again").isEqualTo(Outcome.WAITING);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).hasSize(1);
        assertThat(settlement.settled).isEmpty();

        shards.up(1);
        awaitOutcome(run, Outcome.COMPLETED);
        assertThat(settlement.settled).containsExactly(MONDAY);
    }

    /// T-0617 (Codex's branch review, pass 2): a close completed by a late answer keeps its RFQ cut not sent: the
    /// run fails, so that a trigger sends it.
    @Test
    @DisplayName("a late answer keeps an RFQ cut not sent: the run fails")
    void aLateAnswerKeepsAnRfqCutNotSent() {
        days = new ShardDays(2);
        shards = new FakeShards(days);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.setRfqCut(date -> rfqCuts.add(date));
        run.setRfqLatestMarker(() -> RfqSettlementRecords.NOT_CAUGHT_UP);
        shards.down(1);

        Result result = run.run(MONDAY, "operator", "test");
        assertThat(result.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(result.detail()).contains("has not read RFQ's output to its end");

        shards.up(1);
        awaitOutcome(run, Outcome.FAILED);
        assertThat(rfqCuts).isEmpty();
        assertThat(settlement.settled).as("the close itself completes").containsExactly(MONDAY);
    }

    @Test
    @DisplayName("after a starting point the first close settles the trading days after it")
    void afterAStartingPointTheFirstCloseSettlesTheDaysAfterIt() {
        now.set(instant(MONDAY, 12, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        assertThat(run.catchUp()).isNotNull();
        now.set(instant(TUESDAY, 18, 0));
        run.run(TUESDAY, "operator", "the first close");
        assertThat(settlement.settled).as("Monday and Tuesday, after Friday's starting point")
                .containsExactly(MONDAY, TUESDAY);
    }

    @Test
    @DisplayName("a shard not yet heard of settles nothing")
    void aShardNotYetHeardOfSettlesNothing() {
        days = new ShardDays(2);
        shards = new FakeShards(days);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        days.onDayClosed(0, closedRecord(MONDAY));
        assertThat(run.settleClosedDates()).isEqualTo("nothing every shard has closed yet");
        assertThat(settlement.settled).isEmpty();
    }

    @Test
    @DisplayName("the poller that delivers the last answer does not wait while the run settles")
    void thePollerThatDeliversTheLastAnswerDoesNotWaitWhileTheRunSettles() throws Exception {
        java.util.concurrent.CountDownLatch settling = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch delivered = new java.util.concurrent.CountDownLatch(1);
        EndOfDayRun.Settlement slow = new EndOfDayRun.Settlement() {
            @Override
            public void settle(final LocalDate businessDate, final LocalDate firstSettled) {
                settling.countDown();
                try {
                    release.await();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public boolean isSettled(final LocalDate businessDate, final LocalDate firstSettled) {
                return false;
            }
        };
        // The shard answers on another thread, as the outbound poller does.
        com.soliscode.market.api.Transport<MatchingCommand, com.soliscode.market.api.MatchingEvent> poller =
                new com.soliscode.market.api.Transport<>() {
                    @Override
                    public boolean send(final MatchingCommand command) {
                        if (command.commandType() == CommandType.CLOSE_DAY.wireValue()) {
                            long id = command.orderId();
                            Thread answer = new Thread(() -> {
                                com.soliscode.market.transport.inprocess.MutableMatchingEvent event =
                                        closedRecord(MONDAY);
                                event.fillId(id);
                                days.onDayClosed(0, event);
                                delivered.countDown();
                            });
                            answer.start();
                        }
                        return true;
                    }

                    @Override
                    public com.soliscode.market.api.@Nullable MatchingEvent poll() {
                        return null;
                    }

                    @Override
                    public int drain(final java.util.function.Consumer<com.soliscode.market.api.MatchingEvent> h,
                            final int limit) {
                        return 0;
                    }

                    @Override
                    public void close() {
                    }
                };
        EndOfDayRun run = new EndOfDayRun(poller, VenueCommandSender.direct(poller, 1L), days, List.of(EQUITY),
                sessions(), clock(), slow, Trigger.SCHEDULE, null, Duration.ofSeconds(5));
        endOfDay = run;
        Thread running = new Thread(() -> run.run(MONDAY, "operator", "test"));
        running.start();
        assertThat(settling.await(5, java.util.concurrent.TimeUnit.SECONDS)).as("the run settles").isTrue();
        assertThat(delivered.await(2, java.util.concurrent.TimeUnit.SECONDS))
                .as("the answer's delivery returned while the run still settles").isTrue();
        release.countDown();
        running.join(5_000L);
    }

    @Test
    @DisplayName("two closes waiting on a shard each complete their own run when it answers")
    void twoClosesWaitingOnAShardEachCompleteTheirOwnRun() {
        days = new ShardDays(2);
        shards = new FakeShards(days);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        shards.down(1);
        assertThat(run.run(MONDAY, "operator", "monday").outcome()).isEqualTo(Outcome.WAITING);
        now.set(instant(TUESDAY, 18, 0));
        assertThat(run.run(TUESDAY, "operator", "tuesday").outcome()).isEqualTo(Outcome.WAITING);
        assertThat(run.run(MONDAY, "operator", "monday again").outcome()).as("Monday still waits, not sent again")
                .isEqualTo(Outcome.WAITING);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).hasSize(2);

        shards.up(1);
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (settlement.settled.size() < 2) {
            assertThat(System.nanoTime()).as("both dates settle").isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
        assertThat(settlement.settled).containsExactly(MONDAY, TUESDAY);
    }

    @Test
    @DisplayName("a trigger sends again an RFQ cut that was refused after every shard closed the date")
    void aTriggerSendsAgainARefusedRfqCut() {
        EndOfDayRun run = endOfDay(Trigger.ADMIN_CUT, LocalTime.of(17, 30));
        java.util.concurrent.atomic.AtomicLong latest = new java.util.concurrent.atomic.AtomicLong(20260102L);
        java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean(true);
        run.setRfqCut(date -> {
            rfqCuts.add(date);
            if (refuse.get()) {
                return false;
            }
            latest.set(date);
            return true;
        });
        run.setRfqLatestMarker(latest::get);
        run.run(MONDAY, "operator", "monday"); // the shard closes Monday, the RFQ cut is refused
        refuse.set(false);
        rfqCuts.clear();
        run.onAdminCutCheck();
        assertThat(rfqCuts).as("Monday's RFQ cut goes again").containsExactly(20260105L);
    }

    // ---- RFQ cuts ----

    @Test
    @DisplayName("the RFQ cut goes with the close and the missing dates' cuts go before it in date order")
    void theRfqCutGoesWithTheCloseAndMissingCutsGoBefore() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.setRfqCut(date -> rfqCuts.add(date));
        run.setRfqLatestMarker(() -> 20260102L);
        now.set(instant(WEDNESDAY, 18, 0));

        run.run(WEDNESDAY, "operator", "test");

        assertThat(rfqCuts).containsExactly(20260105L, 20260106L, 20260107L);
    }

    @Test
    @DisplayName("with no RFQ marker yet a refused first cut goes before a later date's")
    void withNoRfqMarkerYetARefusedFirstCutGoesBeforeALaterDates() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        java.util.concurrent.atomic.AtomicBoolean refuse = new java.util.concurrent.atomic.AtomicBoolean(true);
        run.setRfqCut(date -> {
            rfqCuts.add(date);
            return !refuse.get();
        });
        run.setRfqLatestMarker(() -> 0L); // the source has no marker: Monday's was refused
        run.run(MONDAY, "operator", "monday");
        refuse.set(false);
        rfqCuts.clear();
        now.set(instant(TUESDAY, 18, 0));
        run.run(TUESDAY, "operator", "tuesday");
        assertThat(rfqCuts).as("Monday's first, then Tuesday's").containsExactly(20260105L, 20260106L);
    }

    @Test
    @DisplayName("a refused RFQ cut leaves the run incomplete even without settlement")
    void aRefusedRfqCutLeavesTheRunIncomplete() {
        EndOfDayRun run = new EndOfDayRun(shards, VenueCommandSender.direct(shards, 1L), days,
                List.of(EQUITY, FUTURES), sessions(), clock(), null, Trigger.SCHEDULE, null, Duration.ofMillis(200));
        endOfDay = run;
        run.setRfqCut(date -> false);
        Result result = run.run(MONDAY, "operator", "test");
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(shards.closedDate(0)).as("the close itself stands").isEqualTo(20260105L);
    }

    @Test
    @DisplayName("a refused RFQ cut stops the later ones")
    void aRefusedRfqCutStopsTheLaterOnes() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.setRfqCut(date -> {
            rfqCuts.add(date);
            return date != 20260105L;
        });
        run.setRfqLatestMarker(() -> 20260102L);
        now.set(instant(TUESDAY, 18, 0));

        Result result = run.run(TUESDAY, "operator", "test");

        assertThat(rfqCuts).as("Tuesday's not sent after Monday's was refused").containsExactly(20260105L);
        assertThat(result.detail()).contains("the RFQ cut for 2026-01-05 was not taken");
    }

    /// T-0617 (ADR 067, section 6): the RFQ cuts wait for RFQ's settlement source to read RFQ's output to its end;
    /// once it has, the owed ones go, oldest first, and none of the dates it has a marker for.
    @Test
    @DisplayName("the RFQ cuts wait for RFQ's settlement source to catch up, then the owed ones go")
    void theRfqCutsWaitForTheSourceToCatchUp() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.setRfqCut(date -> rfqCuts.add(date));
        java.util.concurrent.atomic.AtomicLong latest = new java.util.concurrent.atomic.AtomicLong(
                RfqSettlementRecords.NOT_CAUGHT_UP);
        run.setRfqLatestMarker(latest::get);
        now.set(instant(WEDNESDAY, 18, 0));
        // The source reads on, and has read Monday's marker once it has caught up.
        Thread caughtUp = new Thread(() -> {
            LockSupport.parkNanos(50_000_000L);
            latest.set(20260105L);
        });
        caughtUp.start();

        Result result = run.run(WEDNESDAY, "operator", "test");

        assertThat(rfqCuts).as("Monday's marker was read: Tuesday's and Wednesday's").containsExactly(20260106L,
                20260107L);
        assertThat(result.outcome()).isNotEqualTo(Outcome.FAILED);
    }

    /// T-0617 (ADR 067, section 6): past `market.eod.close-timeout` with the source behind, the run sends no RFQ cut
    /// and fails; the next trigger sends them once the source has caught up.
    @Test
    @DisplayName("past the time-out with RFQ's source behind no RFQ cut goes and the run fails until the next")
    void pastTheTimeoutNoRfqCutGoesAndTheRunFails() {
        EndOfDayRun run = endOfDay(Trigger.ADMIN_CUT, LocalTime.of(17, 30));
        run.setRfqCut(date -> rfqCuts.add(date));
        java.util.concurrent.atomic.AtomicLong latest = new java.util.concurrent.atomic.AtomicLong(
                RfqSettlementRecords.NOT_CAUGHT_UP);
        run.setRfqLatestMarker(latest::get);

        Result result = run.run(MONDAY, "operator", "monday");

        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.detail()).contains("has not read RFQ's output to its end");
        assertThat(rfqCuts).isEmpty();
        assertThat(shards.closedDate(0)).as("the close itself stands").isEqualTo(20260105L);

        latest.set(0L);
        run.onAdminCutCheck();
        assertThat(rfqCuts).as("the next trigger sends it").containsExactly(20260105L);
    }

    // ---- the schedule's trigger ----

    @Test
    @DisplayName("when an instruments day ends its day orders are cancelled and the run waits for the last")
    void whenAnInstrumentsDayEndsItsDayOrdersAreCancelledAndTheRunWaitsForTheLast() {
        now.set(instant(MONDAY, 16, 40));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);

        run.onInstrumentClosed(EQUITY);
        assertThat(shards.ofType(CommandType.CANCEL_ALL_DAY)).singleElement()
                .satisfies(c -> assertThat(c.instrumentId()).isEqualTo(EQUITY));
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).isEmpty();

        now.set(instant(MONDAY, 17, 15));
        run.onInstrumentClosed(FUTURES);
        awaitOutcome(run, Outcome.COMPLETED);
        assertThat(shards.closedDate(0)).isEqualTo(20260105L);

        shards.commands.clear();
        run.onInstrumentClosed(FUTURES);
        LockSupport.parkNanos(50_000_000L);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).as("a later close of a closed date sends nothing")
                .isEmpty();
    }

    @Test
    @DisplayName("an instrument closed before its day has ended is not at its end of day")
    void anInstrumentClosedBeforeItsDayHasEndedIsNotAtItsEndOfDay() {
        now.set(instant(MONDAY, 12, 0));
        endOfDay(Trigger.SCHEDULE).onInstrumentClosed(EQUITY);
        assertThat(shards.commands).isEmpty();
    }

    @Test
    @DisplayName("a close inside a later session is not the end of an earlier day")
    void aCloseInsideALaterSessionIsNotTheEndOfAnEarlierDay() {
        // Tuesday 16:00: the closing uncross has left the instrument CLOSED, half an hour before its day
        // ends. The last day that ended is Monday, but Tuesday's session has opened since: this close is Tuesday's.
        EndOfDayRun run = new EndOfDayRun(shards, VenueCommandSender.direct(shards, 1L), days, List.of(EQUITY),
                sessions(), clock(), settlement, Trigger.SCHEDULE, null, Duration.ofMillis(200));
        endOfDay = run;
        now.set(instant(TUESDAY, 16, 0));
        run.onInstrumentClosed(EQUITY);
        LockSupport.parkNanos(100_000_000L);
        assertThat(shards.commands).isEmpty();

        now.set(instant(TUESDAY, 16, 30));
        run.onInstrumentClosed(EQUITY);
        awaitOutcome(run, Outcome.COMPLETED);
        assertThat(run.lastResult().businessDate()).isEqualTo(TUESDAY);
    }

    @Test
    @DisplayName("with the manual trigger a close starts nothing")
    void withTheManualTriggerACloseStartsNothing() {
        now.set(instant(MONDAY, 17, 15));
        EndOfDayRun run = endOfDay(Trigger.MANUAL);
        run.onInstrumentClosed(EQUITY);
        run.onInstrumentClosed(FUTURES);
        assertThat(shards.commands).isEmpty();
    }

    // ---- start-up ----

    @Test
    @DisplayName("at start up after the close the day that ended is closed as an ordinary close")
    void atStartUpAfterTheCloseTheDayThatEndedIsClosed() {
        Result result = endOfDay(Trigger.SCHEDULE).catchUp();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).singleElement()
                .satisfies(c -> assertThat(c.quantity()).as("not a start: the venue is outside its hours").isZero());
    }

    /// T-0599 (ADR 062, section 2): the start-up starts settlement's sources once; when they have caught up the
    /// catch-up runs again; a start that fails does not stop the rest of the start-up.
    @Test
    @DisplayName("the start-up starts settlement's sources once, and a start that fails stops nothing else")
    void theStartUpStartsSettlementsSourcesOnce() {
        FakeShards.FakeSettlement failing = new FakeShards.FakeSettlement();
        failing.startFails = true;
        EndOfDayRun other = new EndOfDayRun(shards, VenueCommandSender.direct(shards, 1L), days,
                List.of(EQUITY, FUTURES), sessions(), clock(), failing, Trigger.SCHEDULE, null, Duration.ofMillis(200));
        try {
            Result result = other.catchUp();
            assertThat(failing.starts).isEqualTo(1);
            assertThat(result).as("the start-up's close is sent all the same").isNotNull();
            assertThat(shards.ofType(CommandType.CLOSE_DAY)).hasSize(1);
        } finally {
            other.stop();
        }

        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        settlement.failing.add(MONDAY);
        run.catchUp();
        run.catchUp();
        assertThat(settlement.starts).as("started once").isEqualTo(1);
        assertThat(settlement.settled).isEmpty();
        settlement.failing.clear();
        settlement.caughtUp.run(); // the sources have caught up: settled on the end-of-day thread
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!settlement.settled.contains(MONDAY) && System.nanoTime() < deadline) {
            java.util.concurrent.locks.LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
        assertThat(settlement.settled).contains(MONDAY);
    }

    @Test
    @DisplayName("on a cluster the start-up runs on the end-of-day thread after the read-back")
    void onAClusterTheStartUpRunsOnTheEndOfDayThread() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.catchUpLater();
        awaitOutcome(run, Outcome.COMPLETED);
        assertThat(shards.closedDate(0)).isEqualTo(20260105L);
    }

    @Test
    @DisplayName("at start up inside trading hours a new venue takes the last day as its starting point")
    void atStartUpInsideTradingHoursANewVenueTakesTheLastDayAsItsStartingPoint() {
        now.set(instant(TUESDAY, 12, 0));
        Result result = endOfDay(Trigger.SCHEDULE).catchUp();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.STARTED);
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).singleElement()
                .satisfies(c -> assertThat(c.quantity()).as("a start").isEqualTo(1L));
        assertThat(settlement.settled).as("a starting point settles nothing").isEmpty();
    }

    /// T-0617 (Codex's branch review): a start-up run whose RFQ cut is not sent (RFQ's settlement source behind past
    /// the time-out) keeps the shards' starting point but fails, so that a trigger sends the cut.
    @Test
    @DisplayName("a starting point whose RFQ cut was not sent fails, and the start stands")
    void aStartingPointWhoseRfqCutWasNotSentFails() {
        now.set(instant(TUESDAY, 12, 0));
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.setRfqCut(date -> rfqCuts.add(date));
        run.setRfqLatestMarker(() -> RfqSettlementRecords.NOT_CAUGHT_UP);

        Result result = run.catchUp();

        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.detail()).startsWith("starting point").contains("has not read RFQ's output to its end");
        assertThat(rfqCuts).isEmpty();
        assertThat(shards.ofType(CommandType.CLOSE_DAY)).singleElement()
                .satisfies(c -> assertThat(c.quantity()).as("the start stands").isEqualTo(1L));
    }

    @Test
    @DisplayName("at start up inside trading hours a shard behind is closed as usual")
    void atStartUpInsideTradingHoursAShardBehindIsClosedAsUsual() {
        shards.closedBefore(0, FRIDAY);
        settlement.files.add(FRIDAY);
        now.set(instant(TUESDAY, 12, 0));
        Result result = endOfDay(Trigger.SCHEDULE).catchUp();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(shards.closedDate(0)).isEqualTo(20260105L);
        assertThat(settlement.settled).containsExactly(MONDAY);
    }

    @Test
    @DisplayName("a restart before the first close after a start settles nothing")
    void aRestartBeforeTheFirstCloseAfterAStartSettlesNothing() {
        now.set(instant(TUESDAY, 12, 0));
        endOfDay(Trigger.SCHEDULE).catchUp();
        restart();
        Result result = endOfDay(Trigger.SCHEDULE).catchUp();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.STARTED);
        assertThat(settlement.settled).isEmpty();
    }

    @Test
    @DisplayName("a restart after settlement failed settles the owed date first")
    void aRestartAfterSettlementFailedSettlesTheOwedDateFirst() {
        shards.closedBefore(0, FRIDAY);
        settlement.files.add(FRIDAY);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        settlement.failing.add(MONDAY);
        run.run(MONDAY, "operator", "monday");
        settlement.failing.clear();

        restart();
        now.set(instant(TUESDAY, 18, 0));
        Result result = endOfDay(Trigger.SCHEDULE).catchUp();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(settlement.settled).as("Monday, then Tuesday").containsExactly(MONDAY, TUESDAY);
    }

    @Test
    @DisplayName("at start up with every shard closed the owed steps are done again")
    void atStartUpWithEveryShardClosedTheOwedStepsAreDoneAgain() {
        shards.closedBefore(0, MONDAY);
        Result result = endOfDay(Trigger.SCHEDULE).catchUp();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.ALREADY_COMPLETED);
        assertThat(preOpened()).as("the move, which the process cannot know was made").containsExactly(EQUITY,
                FUTURES);
        assertThat(settlement.settled).containsExactly(MONDAY);
    }

    // ---- the rest ----

    @Test
    @DisplayName("the last day that ended is the one every instrument has finished")
    void theLastDayThatEndedIsTheOneEveryInstrumentHasFinished() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        assertThat(run.lastDayEnded(instant(MONDAY, 16, 40))).isEqualTo(FRIDAY);
        assertThat(run.lastDayEnded(instant(MONDAY, 17, 15))).isEqualTo(MONDAY);
    }

    @Test
    @DisplayName("the run is a timed task that says where the shards are")
    void theRunIsATimedTaskThatSaysWhereTheShardsAre() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        assertThat(run.timedTask().lastOutcome()).isEqualTo(TimedTaskStatus.NOT_YET);
        assertThat(run.tradingDaysBehind(now.get())).as("not known yet").isEqualTo(-1);
        run.run(MONDAY, "operator", "test");
        assertThat(run.timedTask().name()).contains("closed-by-every-shard-2026-01-05");
        assertThat(run.timedTask().lastOutcome()).contains("COMPLETED").contains("up to date");
    }

    @Test
    @DisplayName("T-0522: a gateway other than gateway 1 sends nothing")
    void aGatewayOtherThanGatewayOneSendsNothing() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.follow();
        assertThat(run.run(MONDAY, "operator", "test").outcome()).isEqualTo(Outcome.FAILED);
        assertThat(run.catchUp()).isNull();
        now.set(instant(MONDAY, 17, 15));
        run.onInstrumentClosed(EQUITY);
        run.onInstrumentClosed(FUTURES);
        assertThat(shards.commands).isEmpty();
    }

    @Test
    @DisplayName("a spare that has not read its state back sends nothing and its triggers do nothing")
    void aSpareSendsNothing() {
        VenueCommandSender spare = VenueCommandSender.cluster(1, new VenueCommandSender.Shards() {
            @Override
            public int count() {
                return 1;
            }

            @Override
            public int offer(final int shard, final MatchingCommand command) {
                throw new AssertionError("a spare offers nothing");
            }
        });
        EndOfDayRun run = new EndOfDayRun(shards, spare, days, List.of(EQUITY, FUTURES), sessions(), clock(),
                settlement, Trigger.ADMIN_CUT, LocalTime.of(17, 30), Duration.ofMillis(200));
        endOfDay = run;
        assertThat(run.run(MONDAY, "operator", "test").outcome()).isEqualTo(Outcome.FAILED);
        assertThat(run.onAdminCutCheck()).isNull();
        EndOfDayRun scheduled = new EndOfDayRun(shards, spare, days, List.of(EQUITY, FUTURES), sessions(), clock(),
                settlement, Trigger.SCHEDULE, null, Duration.ofMillis(200));
        now.set(instant(MONDAY, 17, 15));
        scheduled.onInstrumentClosed(EQUITY);
        assertThat(shards.commands).as("a spare's triggers send nothing").isEmpty();
        scheduled.stop();
        spare.stop();
    }

    @Test
    @DisplayName("the test reset forgets the shards' dates")
    void theTestResetForgetsTheShardsDates() {
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.run(MONDAY, "operator", "test");
        run.reset();
        assertThat(days.closedByAll()).isNull();
        assertThat(run.lastResult()).isNull();
    }

    @Test
    @DisplayName("the shard days keep each shard's state from its records")
    void theShardDaysKeepEachShardsStateFromItsRecords() {
        days = new ShardDays(2);
        shards = new FakeShards(days);
        shards.closedBefore(1, MONDAY);
        EndOfDayRun run = endOfDay(Trigger.SCHEDULE);
        run.run(MONDAY, "operator", "test");
        assertThat(days.closedByAll()).isEqualTo(MONDAY);
        ShardDays.Day[] each = days.days();
        assertThat(each[0]).isNotNull();
        assertThat(each[0].firstClosedDate()).isEqualTo(DayClose.toNumber(MONDAY));
    }

    // ---- helpers ----

    /// A new process: a new view of the shards, the same shards and files.
    private void restart() {
        if (endOfDay != null) {
            endOfDay.stop();
        }
        ShardDays fresh = new ShardDays(days.shards());
        FakeShards same = shards;
        days = fresh;
        shards = new FakeShards(fresh);
        shards.copyStateFrom(same);
    }

    private EndOfDayRun endOfDay(final Trigger trigger) {
        return endOfDay(trigger, null);
    }

    private EndOfDayRun endOfDay(final Trigger trigger, final @Nullable LocalTime cut) {
        EndOfDayRun run = new EndOfDayRun(shards, VenueCommandSender.direct(shards, 1L), days,
                List.of(EQUITY, FUTURES), sessions(), clock(), settlement, trigger, cut, Duration.ofMillis(200));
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

    private List<Integer> preOpened() {
        return shards.commands.stream()
                .filter(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue()
                        && c.quantity() == TradingState.PRE_OPEN.wireValue())
                .map(MatchingCommand::instrumentId).toList();
    }

    private static void awaitOutcome(final EndOfDayRun run, final Outcome outcome) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (run.lastResult() == null || run.lastResult().outcome() != outcome) {
            assertThat(System.nanoTime()).as("the run comes to %s", outcome).isLessThan(deadline);
            LockSupport.parkNanos(5_000_000L);
        }
    }

    private static com.soliscode.market.transport.inprocess.MutableMatchingEvent closedRecord(final LocalDate date) {
        com.soliscode.market.transport.inprocess.MutableMatchingEvent event =
                new com.soliscode.market.transport.inprocess.MutableMatchingEvent();
        event.eventType(com.soliscode.market.api.EventType.DAY_CLOSED.wireValue()).execType(DayClose.CLOSED)
                .fillPrice(DayClose.toNumber(date)).fillQuantity(DayClose.toNumber(date))
                .orderId(DayClose.toNumber(date));
        return event;
    }

    private static Instant instant(final LocalDate date, final int hour, final int minute) {
        return ZonedDateTime.of(date, LocalTime.of(hour, minute), NY).toInstant();
    }
}
