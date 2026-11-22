/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.Transport;
import com.soliscode.market.app.config.InstrumentsProperties.InstrumentConfig.Schedule;
import com.soliscode.market.session.DailyVolumeStore;
import com.soliscode.market.session.OrderContextStore;
import com.soliscode.market.session.SessionTradingStateCache;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0255 — `TradingScheduler.moveTo` returns when the session layer holds the state asked for,
/// for good.
///
/// The scheduler writes each state it sends into the session cache at once. The matching layer's
/// `PHASE_CHANGE`s follow later and overwrite the cache one by one: after a move from
/// `CONTINUOUS` to `PRE_OPEN` by way of `CLOSED`, the cache went back to `CLOSED` for a moment,
/// and an order a test sent then was rejected as "not available for trading: CLOSED".
@Tag("unit")
class TradingSchedulerMoveToTest {

    private static final int AAPL = 1;
    private static final long PHASE_CHANGE_DELAY_NANOS = 100_000_000L;

    private final SessionTradingStateCache cache = new SessionTradingStateCache();
    private final List<TradingState> applied = new CopyOnWriteArrayList<>();
    private @Nullable TradingScheduler scheduler;

    @AfterEach
    void tearDown() {
        if (scheduler != null) {
            scheduler.stop();
        }
    }

    @Test
    @DisplayName("a move by way of another state returns only when every phase change has been applied")
    void aMoveByWayOfAnotherStateReturnsOnlyWhenEveryPhaseChangeHasBeenApplied() {
        cache.attachPhaseChangeFeed();
        cache.setState(AAPL, TradingState.CONTINUOUS);
        TradingScheduler s = scheduler(new LateMatchingLayer());

        s.triggerPreOpen(AAPL);

        assertThat(applied).as("the matching layer's CLOSED and PRE_OPEN have both reached the session layer")
                .containsExactly(TradingState.CLOSED, TradingState.PRE_OPEN);
        assertThat(cache.getState(AAPL)).isEqualTo(TradingState.PRE_OPEN);
    }

    @Test
    @DisplayName("where no phase changes feed the cache the move does not wait")
    void whereNoPhaseChangesFeedTheCacheTheMoveDoesNotWait() {
        cache.setState(AAPL, TradingState.CONTINUOUS);
        TradingScheduler s = scheduler(new LateMatchingLayer());
        long start = System.nanoTime();

        s.triggerPreOpen(AAPL);

        assertThat(System.nanoTime() - start).as("no wait").isLessThan(PHASE_CHANGE_DELAY_NANOS);
        assertThat(cache.getState(AAPL)).as("the scheduler's own write").isEqualTo(TradingState.PRE_OPEN);
    }

    private TradingScheduler scheduler(final Transport<MatchingCommand, MatchingEvent> transport) {
        TradingScheduler s = new TradingScheduler(transport, cache, List.of(AAPL), new OrderContextStore(),
                new DailyVolumeStore(), Map.of(AAPL, Schedule.equityDefaults()), ZoneId.of("UTC"),
                Clock.systemUTC());
        scheduler = s;
        return s;
    }

    /// A matching layer and outbound-event poller in one: each state transition it is sent is
    /// announced to the session cache a tenth of a second later, in order, with its token.
    private final class LateMatchingLayer implements Transport<MatchingCommand, MatchingEvent> {

        private volatile @Nullable Thread last;

        @Override
        public boolean send(final MatchingCommand command) {
            if (command.commandType() != CommandType.STATE_TRANSITION.wireValue()) {
                return true;
            }
            final TradingState state = TradingState.fromWireValue((int) command.quantity());
            final long token = command.stopPrice();
            final int instrumentId = command.instrumentId();
            final Thread before = last;
            Thread announce = new Thread(() -> {
                LockSupport.parkNanos(PHASE_CHANGE_DELAY_NANOS);
                try {
                    if (before != null) {
                        before.join();
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (state != null) {
                    cache.updateFromPhaseChange(instrumentId, state, AuctionSubPhase.NONE, 0L, System.nanoTime());
                    applied.add(state);
                }
                if (token > 0) {
                    cache.recordTransitionToken(instrumentId, token);
                }
            }, "late-phase-change");
            announce.setDaemon(true);
            last = announce;
            announce.start();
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
