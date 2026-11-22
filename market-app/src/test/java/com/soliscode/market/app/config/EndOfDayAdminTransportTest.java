/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.admin.SimpleAdminCommand;
import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.session.DailyVolumeStore;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0238 — the admin command `END_OF_DAY`, and where the end-of-day state is kept.
@Tag("unit")
class EndOfDayAdminTransportTest {

    private static final ZoneId UTC = ZoneId.of("UTC");
    // Monday 2026-01-05, 18:00 UTC: the default schedule's day ended at 16:30.
    private static final Instant NOW = Instant.parse("2026-01-05T18:00:00Z");

    private final List<LocalDate> settled = new ArrayList<>();
    private boolean accept = true;
    private final EndOfDayRun run = new EndOfDayRun(new Transport<MatchingCommand, MatchingEvent>() {
        @Override
        public boolean send(final MatchingCommand command) {
            return accept;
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
    }, new DailyVolumeStore(), List.of(1),
            new TradingSessions(instrumentId -> Schedule.equityDefaults(), UTC, () -> TradingCalendar.WEEKDAYS),
            VenueClock.of(Clock.fixed(NOW, UTC)), new EndOfDayLedger(null), settled::add,
            EndOfDayRun.Trigger.SCHEDULE);
    private final EndOfDayAdminTransport transport = new EndOfDayAdminTransport(run);

    @Test
    @DisplayName("the command runs end of day for the date it names")
    void theCommandRunsEndOfDayForTheDateItNames() {
        AdminResponse response = transport.send(endOfDay(20260102L));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(response.correlationId()).isEqualTo(9L);
        assertThat(response.payload()).startsWith("{\"businessDate\":\"2026-01-02\",\"outcome\":\"COMPLETED\"");
        assertThat(settled).containsExactly(LocalDate.of(2026, 1, 2));
    }

    @Test
    @DisplayName("with no date it is for the last trading day that has ended")
    void withNoDateItIsForTheLastTradingDayThatHasEnded() {
        AdminResponse response = transport.send(endOfDay(0L));

        assertThat(response.payload()).contains("\"businessDate\":\"2026-01-05\"");
        assertThat(settled).containsExactly(LocalDate.of(2026, 1, 5));
    }

    @Test
    @DisplayName("sent again for the same date it changes nothing and says so")
    void sentAgainForTheSameDateItChangesNothingAndSaysSo() {
        transport.send(endOfDay(20260105L));

        AdminResponse again = transport.send(endOfDay(20260105L));

        assertThat(again.status()).isEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(again.payload()).contains("\"outcome\":\"ALREADY_COMPLETED\"");
        assertThat(settled).hasSize(1);
    }

    @Test
    @DisplayName("a run that does not complete is answered as an error")
    void aRunThatDoesNotCompleteIsAnsweredAsAnError() {
        accept = false;

        AdminResponse response = transport.send(endOfDay(20260105L));

        assertThat(response.status()).isEqualTo(AdminResponseStatus.ERROR.wireValue());
        assertThat(response.payload()).contains("did not complete");
    }

    @Test
    @DisplayName("a parameter that is not a date is refused")
    void aParameterThatIsNotADateIsRefused() {
        AdminResponse response = transport.send(endOfDay(20261345L));

        assertThat(response.status()).isNotEqualTo(AdminResponseStatus.OK.wireValue());
        assertThat(response.payload()).contains("not a date");
        assertThat(settled).isEmpty();
    }

    @Test
    @DisplayName("the state directory is the configured one or beside the snapshots or none")
    void theStateDirectoryIsTheConfiguredOneOrBesideTheSnapshotsOrNone() {
        assertThat(EndOfDayConfiguration.stateDirectory(
                new EodProperties("/out", "17:00", "UTC", null, null, "/var/venue/eod"),
                new PersistenceProperties(true, 60, "/p/commands", "/p/events", "/p/snapshots")))
                .isEqualTo(Path.of("/var/venue/eod"));
        assertThat(EndOfDayConfiguration.stateDirectory(
                new EodProperties("/out", "17:00", "UTC", null, null, null),
                new PersistenceProperties(true, 60, "/p/commands", "/p/events", "/p/snapshots")))
                .as("not the settlement output directory").isEqualTo(Path.of("/p/end-of-day"));
        assertThat(EndOfDayConfiguration.stateDirectory(
                new EodProperties("/out", "17:00", "UTC", null, null, null),
                new PersistenceProperties(false, 60, null, null, "/p/snapshots")))
                .as("no persistence: in memory").isNull();
        assertThat(EndOfDayConfiguration.stateDirectory(null, null)).isNull();
    }

    @Test
    @DisplayName("the trigger is schedule unless manual is configured")
    void theTriggerIsScheduleUnlessManualIsConfigured() {
        assertThat(EndOfDayConfiguration.trigger(null)).isEqualTo(EndOfDayRun.Trigger.SCHEDULE);
        assertThat(EndOfDayConfiguration.trigger(new EodProperties("/out", "17:00", "UTC", null, null, null)))
                .isEqualTo(EndOfDayRun.Trigger.SCHEDULE);
        assertThat(EndOfDayConfiguration.trigger(new EodProperties("/out", "17:00", "UTC", null, " manual ", null)))
                .isEqualTo(EndOfDayRun.Trigger.MANUAL);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> EndOfDayConfiguration.trigger(
                new EodProperties("/out", "17:00", "UTC", null, "nightly", null)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("market.eod.trigger")
                .hasMessageContaining("nightly");
    }

    private static SimpleAdminCommand endOfDay(final long businessDate) {
        return new SimpleAdminCommand().withCommandType(AdminCommandType.END_OF_DAY.wireValue())
                .withInstrumentId(-1).withParameter(businessDate).withCorrelationId(9L);
    }
}
