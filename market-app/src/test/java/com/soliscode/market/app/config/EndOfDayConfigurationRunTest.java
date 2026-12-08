/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.Transport;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.eod.EodController;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.RfqCommandOutbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0238, T-0307: the end-of-day run the wiring makes settles where settlement is configured and
/// cuts the RFQ engine's day where the RFQ engine runs.
@Tag("unit")
class EndOfDayConfigurationRunTest {

    private static final LocalDate MONDAY = LocalDate.of(2026, 1, 5);

    @SuppressWarnings("unchecked")
    private final Transport<MatchingCommand, MatchingEvent> matching = mock(Transport.class);
    @SuppressWarnings("unchecked")
    private final Transport<RfqCommand, RfqEvent> rfq = mock(Transport.class);

    @SuppressWarnings("unchecked")
    private EndOfDayRun run(final @Nullable EodController controller, final boolean rfqEngine) {
        when(matching.send(any())).thenReturn(true);
        when(rfq.send(any())).thenReturn(true);
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (controller != null) {
            beans.addBean("eodController", controller);
        }
        if (rfqEngine) {
            // T-0614: RFQ runs here where its venue outbox is made (its engine, or a gateway on RFQ's cluster).
            beans.addBean("rfqVenueCommands", new RfqCommandOutbox(rfq));
        }
        ObjectProvider<RfqCommandOutbox> rfqTransport = mock(ObjectProvider.class);
        when(rfqTransport.getIfAvailable()).thenReturn(new RfqCommandOutbox(rfq));
        ShardDays days = new ShardDays(1);
        FakeShards shards = new FakeShards(days);
        return new EndOfDayConfiguration().endOfDayRun(shards, new DailyVolumeStore(),
                new InstrumentsProperties(null),
                new TradingSessions(id -> Schedule.equityDefaults(), ZoneOffset.UTC, () -> TradingCalendar.WEEKDAYS),
                VenueClock.of(Clock.fixed(Instant.parse("2026-01-05T22:00:00Z"), ZoneOffset.UTC)),
                VenueCommandSender.direct(shards, 1L), days, beans.getBeanProvider(EodController.class),
                beans.getBeanProvider(EodProperties.class), beans.getBeanProvider(
                        com.soliscode.market.session.ArtioOutboundEventPoller.class),
                beans.getBeanProvider(TestResetService.class), beans, rfqTransport,
                beans.getBeanProvider(MatchingChannelCluster.class),
                beans.getBeanProvider(EodConfiguration.RfqSettlementSource.class),
                beans.getBeanProvider(EodConfiguration.MatchingSources.class));
    }

    @Test
    void withSettlementAndTheRfqEngineTheRunSettlesAndCutsTheRfqDay() {
        EodController controller = mock(EodController.class);
        EndOfDayRun run = run(controller, true);
        try {
            EndOfDayRun.Result result = run.run(MONDAY, "operator", "test");

            assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            assertThat(run.trigger()).isEqualTo(EndOfDayRun.Trigger.SCHEDULE);
            verify(controller).settle(MONDAY, MONDAY);
            verify(rfq).send(any());
        } finally {
            run.stop();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void theStartUpRunsAtOnceOffAClusterAndAfterTheReadBackOnOne() throws Exception {
        EndOfDayRun run = mock(EndOfDayRun.class);
        ObjectProvider<MatchingChannelCluster> none = mock(ObjectProvider.class);
        new EndOfDayConfiguration().endOfDayCatchUp(run, none).run(null);
        verify(run).catchUp();

        EndOfDayRun clustered = mock(EndOfDayRun.class);
        ObjectProvider<MatchingChannelCluster> cluster = mock(ObjectProvider.class);
        when(cluster.getIfAvailable()).thenReturn(mock(MatchingChannelCluster.class));
        new EndOfDayConfiguration().endOfDayCatchUp(clustered, cluster).run(null);
        verify(clustered, never()).catchUp();
    }

    @Test
    void withoutThemTheRunNeitherSettlesNorCutsAnRfqDay() {
        EndOfDayRun run = run(null, false);
        try {
            EndOfDayRun.Result result = run.run(MONDAY, "operator", "test");

            assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            assertThat(result.detail()).contains("no settlement configured");
            verify(rfq, never()).send(any());
        } finally {
            run.stop();
        }
    }
}
