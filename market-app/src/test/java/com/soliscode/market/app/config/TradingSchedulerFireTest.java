/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0423: the transition each boundary of an instrument's day sends, and how the session layer's
/// cache follows it.
@Tag("unit")
class TradingSchedulerFireTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final InstrumentsProperties.InstrumentConfig.Schedule DAY =
            InstrumentsProperties.InstrumentConfig.Schedule.equityDefaults();

    /// A sent transition: state, sub-phase wire, deadline and marker.
    private record Sent(long state, long subPhase, long deadline, long marker) {
    }

    private static final class Recording implements Transport<MatchingCommand, MatchingEvent> {
        private final List<Sent> sent = new ArrayList<>();
        private boolean accept = true;

        @Override
        public boolean send(final MatchingCommand command) {
            if (accept) {
                sent.add(new Sent(command.quantity(), command.displayQuantity(), command.price(),
                        command.minQuantity()));
            }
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
    }

    private final Recording transport = new Recording();
    private final SessionTradingStateCache cache = new SessionTradingStateCache();
    private final TradingScheduler scheduler = new TradingScheduler(transport, cache, List.of(1, 2),
            new OrderContextStore(), new DailyVolumeStore(), Map.of(1, DAY, 2, DAY), NY,
            Clock.fixed(ZonedDateTime.of(2026, 5, 4, 8, 0, 0, 0, NY).toInstant(), NY));

    private Sent fire(final TradingScheduler.Boundary boundary) {
        transport.sent.clear();
        scheduler.fire(1, boundary, DAY, LocalTime.of(12, 0));
        assertThat(transport.sent).isNotEmpty();
        return transport.sent.get(transport.sent.size() - 1);
    }

    private static long wire(final AuctionSubPhase subPhase) {
        return subPhase.wireValue() + 1L;
    }

    @Test
    @DisplayName("each boundary sends its transition, marked as the schedule's")
    void eachBoundarySendsItsTransition() {
        Sent open = fire(TradingScheduler.Boundary.OPEN);
        assertThat(open.state()).isEqualTo(TradingState.CONTINUOUS.wireValue());
        assertThat(open.marker()).isNotZero().isNotEqualTo(TradingScheduler.SCHEDULED_MARKER);

        Sent openingUncross = fire(TradingScheduler.Boundary.OPENING_UNCROSS);
        assertThat(openingUncross.state()).isEqualTo(TradingState.OPENING_AUCTION.wireValue());
        assertThat(openingUncross.subPhase()).isEqualTo(wire(AuctionSubPhase.UNCROSSING));
        assertThat(openingUncross.marker()).isEqualTo(open.marker());

        transport.sent.clear();
        scheduler.fire(1, TradingScheduler.Boundary.PRE_CLOSE, DAY, LocalTime.NOON);
        assertThat(transport.sent).hasSize(2);
        assertThat(transport.sent.get(0).state()).isEqualTo(TradingState.PRE_CLOSE.wireValue());
        Sent collecting = transport.sent.get(1);
        assertThat(collecting.state()).isEqualTo(TradingState.CLOSING_AUCTION.wireValue());
        assertThat(collecting.subPhase()).isEqualTo(wire(AuctionSubPhase.COLLECTING));
        assertThat(collecting.deadline()).isPositive();
        assertThat(collecting.marker()).isEqualTo(TradingScheduler.SCHEDULED_MARKER);

        Sent closingUncross = fire(TradingScheduler.Boundary.CLOSING_UNCROSS);
        assertThat(closingUncross.state()).isEqualTo(TradingState.CLOSING_AUCTION.wireValue());
        assertThat(closingUncross.subPhase()).isEqualTo(wire(AuctionSubPhase.UNCROSSING));

        Sent closed = fire(TradingScheduler.Boundary.POST_CLOSE_END);
        assertThat(closed.state()).isEqualTo(TradingState.CLOSED.wireValue());
        assertThat(cache.getState(1)).isEqualTo(TradingState.CLOSED);

        Sent intraday = fire(TradingScheduler.Boundary.INTRADAY_AUCTION);
        assertThat(intraday.state()).isEqualTo(TradingState.INTRADAY_AUCTION.wireValue());
        assertThat(intraday.subPhase()).isEqualTo(wire(AuctionSubPhase.COLLECTING));
        assertThat(intraday.deadline()).isPositive();
    }

    @Test
    @DisplayName("a scheduled move leaves a halted instrument's cached state alone")
    void scheduledMoveLeavesAHaltedInstrument() {
        cache.setState(1, TradingState.HALTED);
        fire(TradingScheduler.Boundary.CLOSING_UNCROSS);
        assertThat(cache.getState(1)).isEqualTo(TradingState.HALTED);

        // An ordinary transition moves it.
        scheduler.transition(1, TradingState.CONTINUOUS, AuctionSubPhase.NONE, 0L);
        assertThat(cache.getState(1)).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a transition for every instrument (-1) moves each one's cached state")
    void transitionForEveryInstrument() {
        scheduler.transition(-1, TradingState.PRE_OPEN, AuctionSubPhase.NONE, 0L);
        assertThat(cache.getState(1)).isEqualTo(TradingState.PRE_OPEN);
        assertThat(cache.getState(2)).isEqualTo(TradingState.PRE_OPEN);
    }

    @Test
    @DisplayName("a transition the matching queue refuses leaves the cached state alone")
    void refusedTransitionLeavesTheCache() {
        cache.setState(1, TradingState.CONTINUOUS);
        transport.accept = false;
        scheduler.transition(1, TradingState.CLOSED, AuctionSubPhase.NONE, 0L);
        assertThat(cache.getState(1)).isEqualTo(TradingState.CONTINUOUS);
    }
}
