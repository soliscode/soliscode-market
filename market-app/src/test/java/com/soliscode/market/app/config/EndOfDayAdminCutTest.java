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
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.EndOfDayRun.Outcome;
import com.soliscode.market.app.config.EndOfDayRun.Result;
import com.soliscode.market.app.config.EndOfDayRun.Trigger;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.session.DailyVolumeStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0248 (Feature 029 Rule EOD-1, ADR-040) — the administrative cut: a market that never closes
/// has its end of day at `market.eod.admin-cut-time` on each trading day, in the venue's zone and
/// on the venue clock, and a cut missed while the venue was down is caught up once per business date.
///
/// January 2026 in New York, weekdays trading: Friday the 2nd, Monday the 5th to Friday the 9th.
/// The cut is at 20:00.
@Tag("unit")
class EndOfDayAdminCutTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final LocalTime CUT = LocalTime.of(20, 0);
    private static final LocalDate FRIDAY = LocalDate.of(2026, 1, 2);
    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);
    private static final LocalDate TUESDAY = LocalDate.of(2026, 1, 6);
    private static final LocalDate WEDNESDAY = LocalDate.of(2026, 1, 7);
    private static final LocalDate NEXT_FRIDAY = LocalDate.of(2026, 1, 9);
    private static final LocalDate SATURDAY = LocalDate.of(2026, 1, 10);

    private final AtomicReference<Instant> now = new AtomicReference<>(at(MONDAY, 12, 0));
    private final RecordingTransport transport = new RecordingTransport();
    private final List<LocalDate> settled = new ArrayList<>();
    private final EndOfDayLedger ledger = new EndOfDayLedger(null);

    @Test
    @DisplayName("at the cut the days end of day runs while trading goes on and only once")
    void atTheCutTheDaysEndOfDayRunsWhileTradingGoesOnAndOnlyOnce() {
        ledger.markCompleted(FRIDAY);
        EndOfDayRun run = run();

        now.set(at(MONDAY, 19, 59));
        assertThat(run.onAdminCutCheck()).as("before the cut").isNull();

        now.set(at(MONDAY, 20, 0));
        Result result = run.onAdminCutCheck();
        assertThat(result).isNotNull();
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.businessDate()).isEqualTo(MONDAY);
        assertThat(settled).containsExactly(MONDAY);
        assertThat(commandTypes()).as("Day orders cancelled and the day's end marked")
                .startsWith(CommandType.CANCEL_ALL_DAY.wireValue(), CommandType.EOD_CUT.wireValue());

        now.set(at(MONDAY, 20, 1));
        assertThat(run.onAdminCutCheck()).as("once per business date").isNull();
        assertThat(settled).containsExactly(MONDAY);
    }

    @Test
    @DisplayName("cuts missed while the venue was down are caught up oldest first on trading days only")
    void cutsMissedWhileTheVenueWasDownAreCaughtUpOldestFirstOnTradingDaysOnly() {
        ledger.markCompleted(FRIDAY);
        EndOfDayRun run = run();
        now.set(at(WEDNESDAY, 21, 0));

        assertThat(run.tradingDaysBehind(now.get())).isEqualTo(3);
        Result last = run.onAdminCutCheck();

        assertThat(settled).as("the weekend has no cut").containsExactly(MONDAY, TUESDAY, WEDNESDAY);
        assertThat(last).isNotNull();
        assertThat(last.businessDate()).isEqualTo(WEDNESDAY);
        assertThat(run.onAdminCutCheck()).isNull();
        assertThat(run.tradingDaysBehind(now.get())).isZero();
    }

    @Test
    @DisplayName("on a day that does not trade there is no cut")
    void onADayThatDoesNotTradeThereIsNoCut() {
        ledger.markCompleted(NEXT_FRIDAY);
        EndOfDayRun run = run();
        now.set(at(SATURDAY, 21, 0));

        assertThat(run.onAdminCutCheck()).isNull();
        assertThat(settled).isEmpty();
    }

    @Test
    @DisplayName("a venue with no end of day on record starts from the last cut")
    void aVenueWithNoEndOfDayOnRecordStartsFromTheLastCut() {
        EndOfDayRun run = run();
        now.set(at(MONDAY, 21, 0));

        assertThat(run.onAdminCutCheck()).isNull();
        assertThat(settled).as("nothing from before the venue's start is settled").isEmpty();
        assertThat(ledger.lastCompleted()).isEqualTo(MONDAY);

        now.set(at(TUESDAY, 20, 0));
        assertThat(run.onAdminCutCheck()).isNotNull();
        assertThat(settled).containsExactly(TUESDAY);
    }

    @Test
    @DisplayName("the timed task says when the next cut is")
    void theTimedTaskSaysWhenTheNextCutIs() {
        ledger.markCompleted(FRIDAY);
        EndOfDayRun run = run();
        now.set(at(FRIDAY, 21, 0));

        TimedTaskStatus task = run.timedTask();
        assertThat(task.name()).startsWith("end-of-day/run/ADMIN_CUT/");
        assertThat(task.nextFiring()).as("the weekend skipped").isEqualTo(at(MONDAY, 20, 0));
    }

    @Test
    @DisplayName("another trigger has no administrative cut")
    void anotherTriggerHasNoAdministrativeCut() {
        EndOfDayRun run = new EndOfDayRun(transport, new DailyVolumeStore(), List.of(1), sessions(), clock(), ledger,
                settled::add, Trigger.SCHEDULE, CUT);
        now.set(at(MONDAY, 21, 0));
        assertThat(run.onAdminCutCheck()).isNull();
        assertThat(run.nextAdminCut(now.get())).isNull();
    }

    @Test
    @DisplayName("the configuration needs a cut time for the administrative cut and refuses a bad one")
    void theConfigurationNeedsACutTimeForTheAdministrativeCutAndRefusesABadOne() {
        assertThat(EndOfDayConfiguration.adminCutTime(eod("ADMIN_CUT", "17:30"), Trigger.ADMIN_CUT))
                .isEqualTo(LocalTime.of(17, 30));
        assertThat(EndOfDayConfiguration.adminCutTime(eod("SCHEDULE", "17:30"), Trigger.SCHEDULE)).isNull();
        assertThat(EndOfDayConfiguration.trigger(eod("admin_cut", ""))).isEqualTo(Trigger.ADMIN_CUT);
        assertThatThrownBy(() -> EndOfDayConfiguration.adminCutTime(eod("ADMIN_CUT", ""), Trigger.ADMIN_CUT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("market.eod.admin-cut-time is required");
        assertThatThrownBy(() -> EndOfDayConfiguration.adminCutTime(eod("ADMIN_CUT", "5pm"), Trigger.ADMIN_CUT))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("'5pm' is not HH:mm");
        assertThatThrownBy(() -> EndOfDayConfiguration.trigger(eod("CUT", "")))
                .hasMessageContaining("is not SCHEDULE, MANUAL or ADMIN_CUT");
    }

    private EndOfDayRun run() {
        return new EndOfDayRun(transport, new DailyVolumeStore(), List.of(1), sessions(), clock(), ledger,
                settled::add, Trigger.ADMIN_CUT, CUT);
    }

    private static EodProperties eod(final String trigger, final String cutTime) {
        return new EodProperties("", cutTime, "", null, trigger, null);
    }

    private List<Integer> commandTypes() {
        return transport.commands.stream().map(MatchingCommand::commandType).toList();
    }

    private static TradingSessions sessions() {
        return new TradingSessions(instrumentId -> Schedule.equityDefaults(), NY, () -> TradingCalendar.WEEKDAYS);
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

    private static Instant at(final LocalDate date, final int hour, final int minute) {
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
