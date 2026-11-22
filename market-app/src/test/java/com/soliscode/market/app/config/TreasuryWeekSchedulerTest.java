/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
import com.soliscode.market.api.ScaledVenueClock;
import com.soliscode.market.api.TradingCalendar;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Auctions;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.BreakState;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.app.config.TradingScheduler.Boundary;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0291: the trading scheduler arms a Treasury week's boundaries: the open on the evening before
/// each trading day, the close on the trading day, no calls, and nothing over the weekend. The
/// firing tests start the clock a moment before a boundary, so each waits under a second.
@Tag("unit")
class TreasuryWeekSchedulerTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int UST = 3;
    private static final LocalDate SUNDAY = LocalDate.of(2026, 1, 11);
    private static final LocalDate MONDAY = SUNDAY.plusDays(1);
    private static final LocalDate FRIDAY = SUNDAY.plusDays(5);
    private static final Schedule TREASURY = new Schedule(LocalTime.of(18, 30), null, null, null,
            LocalTime.of(17, 30), null, true, Auctions.NONE, BreakState.CLOSED);

    private final RecordingTransport transport = new RecordingTransport();
    private @Nullable TradingScheduler scheduler;

    @AfterEach
    void stop() {
        if (scheduler != null) {
            scheduler.stop();
        }
    }

    private static Instant at(final LocalDate date, final int hour, final int minute) {
        return LocalDateTime.of(date, LocalTime.of(hour, minute)).atZone(NY).toInstant();
    }

    private TradingScheduler scheduler(final Clock clock) {
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(), List.of(UST),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(UST, TREASURY), NY, clock);
        s.setTradingCalendar(TradingCalendar.WEEKDAYS);
        scheduler = s;
        return s;
    }

    @Test
    @DisplayName("the open is armed the evening before the close on the trading day and no calls")
    void theOpenIsArmedTheEveningBeforeTheCloseOnTheTradingDayAndNoCalls() {
        TradingScheduler s = scheduler(Clock.fixed(at(SUNDAY, 9, 0), NY));
        assertThat(s.nextFiring(UST, Boundary.OPEN, null)).isEqualTo(at(SUNDAY, 18, 30));
        assertThat(s.nextFiring(UST, Boundary.POST_CLOSE_END, null)).isEqualTo(at(MONDAY, 17, 30));
        assertThat(s.nextFiring(UST, Boundary.OPENING_UNCROSS, null)).isNull();
        assertThat(s.nextFiring(UST, Boundary.PRE_CLOSE, null)).isNull();
        assertThat(s.nextFiring(UST, Boundary.CLOSING_UNCROSS, null)).isNull();
    }

    @Test
    @DisplayName("after fridays close the next open is sunday evening")
    void afterFridaysCloseTheNextOpenIsSundayEvening() {
        TradingScheduler s = scheduler(Clock.fixed(at(FRIDAY, 17, 45), NY));
        assertThat(s.nextFiring(UST, Boundary.OPEN, null)).isEqualTo(at(FRIDAY.plusDays(2), 18, 30));
        assertThat(s.nextFiring(UST, Boundary.POST_CLOSE_END, null)).isEqualTo(at(FRIDAY.plusDays(3), 17, 30));
        assertThat(s.scheduledState(UST).state()).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("sundays open fires continuous and mondays close fires closed")
    void sundaysOpenFiresContinuousAndMondaysCloseFiresClosed() {
        ScaledVenueClock clock = new ScaledVenueClock(at(SUNDAY, 18, 30).minusMillis(300), Instant.now(), 1.0);
        TradingScheduler s = new TradingScheduler(transport, new SessionTradingStateCache(), List.of(UST),
                new OrderContextStore(), new DailyVolumeStore(), Map.of(UST, TREASURY), NY, clock, null);
        s.setTradingCalendar(TradingCalendar.WEEKDAYS);
        scheduler = s;
        s.start();
        LockSupport.parkNanos(900_000_000L);
        assertThat(transport.states()).as("the open").contains(TradingState.CONTINUOUS);

        transport.commands.clear();
        clock.setTime(at(MONDAY, 17, 30).minusMillis(300));
        LockSupport.parkNanos(900_000_000L);
        assertThat(transport.states()).as("the close, straight from continuous trading")
                .contains(TradingState.CLOSED).doesNotContain(TradingState.CLOSING_AUCTION);
    }

    private static final class RecordingTransport implements Transport<MatchingCommand, MatchingEvent> {
        private final ConcurrentLinkedQueue<MatchingCommand> commands = new ConcurrentLinkedQueue<>();

        List<TradingState> states() {
            return commands.stream().filter(c -> c.commandType() == CommandType.STATE_TRANSITION.wireValue())
                    .map(c -> TradingState.fromWireValue((int) c.quantity())).filter(Objects::nonNull)
                    .toList();
        }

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
