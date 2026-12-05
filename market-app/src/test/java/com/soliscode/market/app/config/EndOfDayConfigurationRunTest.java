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
import com.soliscode.market.rfq.RfqEngine;
import com.soliscode.market.session.DailyVolumeStore;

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
            beans.addBean("rfqEngine", mock(RfqEngine.class));
        }
        ObjectProvider<Transport<RfqCommand, RfqEvent>> rfqTransport = mock(ObjectProvider.class);
        when(rfqTransport.getIfAvailable()).thenReturn(rfq);
        return new EndOfDayConfiguration().endOfDayRun(matching, new DailyVolumeStore(),
                new InstrumentsProperties(null),
                new TradingSessions(id -> Schedule.equityDefaults(), ZoneOffset.UTC, () -> TradingCalendar.WEEKDAYS),
                VenueClock.of(Clock.fixed(Instant.parse("2026-01-05T22:00:00Z"), ZoneOffset.UTC)),
                new EndOfDayLedger(null), beans.getBeanProvider(EodController.class),
                beans.getBeanProvider(EodProperties.class), beans.getBeanProvider(
                        com.soliscode.market.session.ArtioOutboundEventPoller.class),
                beans.getBeanProvider(TestResetService.class), beans, rfqTransport,
                beans.getBeanProvider(MatchingChannelCluster.class));
    }

    @Test
    void withSettlementAndTheRfqEngineTheRunSettlesAndCutsTheRfqDay() {
        EodController controller = mock(EodController.class);
        EndOfDayRun run = run(controller, true);
        try {
            EndOfDayRun.Result result = run.run(MONDAY, "operator", "test");

            assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            assertThat(result.detail()).contains("settlement cut run");
            assertThat(run.trigger()).isEqualTo(EndOfDayRun.Trigger.SCHEDULE);
            verify(controller).settle(MONDAY);
            verify(rfq).send(any());
        } finally {
            run.stop();
        }
    }

    @Test
    void withoutThemTheRunNeitherSettlesNorCutsAnRfqDay() {
        EndOfDayRun run = run(null, false);
        try {
            EndOfDayRun.Result result = run.run(MONDAY, "operator", "test");

            assertThat(result.outcome()).isEqualTo(EndOfDayRun.Outcome.COMPLETED);
            assertThat(result.detail()).doesNotContain("settlement");
            verify(rfq, never()).send(any());
        } finally {
            run.stop();
        }
    }
}
