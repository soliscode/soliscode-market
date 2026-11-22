/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("unit")
class SessionTradingStateCacheTest {

    private SessionTradingStateCache cache;

    @BeforeEach
    void setUp() {
        cache = new SessionTradingStateCache();
    }

    @Test
    @DisplayName("should return closed when state not set")
    void shouldReturnClosedWhenStateNotSet() {
        assertThat(cache.getState(1)).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("should return set state after set state")
    void shouldReturnSetStateAfterSetState() {
        cache.setState(1, TradingState.CONTINUOUS);
        assertThat(cache.getState(1)).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("should update state when set called twice")
    void shouldUpdateStateWhenSetCalledTwice() {
        cache.setState(1, TradingState.CONTINUOUS);
        cache.setState(1, TradingState.HALTED);
        assertThat(cache.getState(1)).isEqualTo(TradingState.HALTED);
    }

    @Test
    @DisplayName("should isolate per instrument")
    void shouldIsolatePerInstrument() {
        cache.setState(1, TradingState.CONTINUOUS);
        cache.setState(2, TradingState.HALTED);
        assertThat(cache.getState(1)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(cache.getState(2)).isEqualTo(TradingState.HALTED);
    }

    @Test
    @DisplayName("should be visible from different thread")
    void shouldBeVisibleFromDifferentThread() throws Exception {
        CountDownLatch ready = new CountDownLatch(1);
        AtomicReference<TradingState> observed = new AtomicReference<>();

        cache.setState(1, TradingState.CONTINUOUS);

        Thread reader = new Thread(() -> {
            observed.set(cache.getState(1));
            ready.countDown();
        });
        reader.start();
        ready.await();

        assertThat(observed.get()).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("should set and get circuit breaker")
    void shouldSetAndGetCircuitBreaker() {
        assertThat(cache.isCircuitBreakerTriggered(1)).isFalse();
        cache.setCircuitBreaker(1, true);
        assertThat(cache.isCircuitBreakerTriggered(1)).isTrue();
        cache.setCircuitBreaker(1, false);
        assertThat(cache.isCircuitBreakerTriggered(1)).isFalse();
    }

    // ----- Feature 035 (Chunk 3): PhaseSnapshot extensions -----

    @Test
    @DisplayName("should return latest sub phase when phase change received")
    void shouldReturnLatestSubPhaseWhenPhaseChangeReceived() {
        cache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, 0L, 100L);
        assertThat(cache.getSubPhase(1)).isEqualTo(AuctionSubPhase.COLLECTING);

        cache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.UNCROSSING, 0L, 200L);
        assertThat(cache.getSubPhase(1)).isEqualTo(AuctionSubPhase.UNCROSSING);
    }

    @Test
    @DisplayName("should return uncross deadline when phase change received")
    void shouldReturnUncrossDeadlineWhenPhaseChangeReceived() {
        cache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, 1234L, 100L);

        assertThat(cache.getAuctionUncrossDeadlineNanos(1)).isEqualTo(1234L);
    }

    @Test
    @DisplayName("should return none sub phase when not yet set")
    void shouldReturnNoneSubPhaseWhenNotYetSet() {
        assertThat(cache.getSubPhase(99)).isEqualTo(AuctionSubPhase.NONE);
    }

    @Test
    @DisplayName("should return zero deadline when not yet set")
    void shouldReturnZeroDeadlineWhenNotYetSet() {
        assertThat(cache.getAuctionUncrossDeadlineNanos(99)).isZero();
    }

    @Test
    @DisplayName("should return snapshot with state sub phase deadline")
    void shouldReturnSnapshotWithStateSubPhaseDeadline() {
        cache.updateFromPhaseChange(7, TradingState.CLOSING_AUCTION,
                AuctionSubPhase.COLLECTING, 5_555L, 999L);

        SessionTradingStateCache.PhaseSnapshot snap = cache.snapshot(7);

        assertThat(snap.state()).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(snap.subPhase()).isEqualTo(AuctionSubPhase.COLLECTING);
        assertThat(snap.auctionUncrossDeadlineNanos()).isEqualTo(5_555L);
        assertThat(snap.updatedNanos()).isEqualTo(999L);
    }

    @Test
    @DisplayName("should preserve sub phase when set state called after phase change")
    void shouldPreserveSubPhaseWhenSetStateCalledAfterPhaseChange() {
        cache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, 1234L, 100L);
        // setState updates only the TradingState field — sub-phase and
        // deadline survive.
        cache.setState(1, TradingState.PRE_OPEN);

        assertThat(cache.getState(1)).isEqualTo(TradingState.PRE_OPEN);
        assertThat(cache.getSubPhase(1)).isEqualTo(AuctionSubPhase.COLLECTING);
        assertThat(cache.getAuctionUncrossDeadlineNanos(1)).isEqualTo(1234L);
    }

    @Test
    @DisplayName("should fire transition listener on set state")
    void shouldFireTransitionListenerOnSetState() {
        final List<Object[]> events = new ArrayList<>();
        cache.addTransitionListener((id, state, reason, nanos) ->
                events.add(new Object[] {id, state, reason, nanos}));

        cache.setState(7, TradingState.HALTED);

        assertThat(events).hasSize(1);
        assertThat(events.get(0)[0]).isEqualTo(7);
        assertThat(events.get(0)[1]).isEqualTo(TradingState.HALTED);
        assertThat(events.get(0)[2]).isEqualTo(0);
        assertThat((long) events.get(0)[3]).isPositive();
    }

    @Test
    @DisplayName("should fire transition listener on update from phase change")
    void shouldFireTransitionListenerOnUpdateFromPhaseChange() {
        final List<Object[]> events = new ArrayList<>();
        cache.addTransitionListener((id, state, reason, nanos) ->
                events.add(new Object[] {id, state, reason, nanos}));

        cache.updateFromPhaseChange(11, TradingState.CONTINUOUS,
                AuctionSubPhase.NONE, 0L, 42_000L);

        assertThat(events).hasSize(1);
        assertThat(events.get(0)[0]).isEqualTo(11);
        assertThat(events.get(0)[1]).isEqualTo(TradingState.CONTINUOUS);
        assertThat(events.get(0)[2]).isEqualTo(0);
        assertThat(events.get(0)[3]).isEqualTo(42_000L);
    }

    @Test
    @DisplayName("should fan out transition to multiple listeners")
    void shouldFanOutTransitionToMultipleListeners() {
        final List<TradingState> a = new ArrayList<>();
        final List<TradingState> b = new ArrayList<>();
        cache.addTransitionListener((id, state, r, n) -> a.add(state));
        cache.addTransitionListener((id, state, r, n) -> b.add(state));

        cache.setState(1, TradingState.HALTED);
        cache.setState(1, TradingState.CONTINUOUS);

        assertThat(a).containsExactly(TradingState.HALTED, TradingState.CONTINUOUS);
        assertThat(b).containsExactly(TradingState.HALTED, TradingState.CONTINUOUS);
        assertThat(cache.transitionListenerCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("phase change that changes nothing does not fire the transition listeners")
    void phaseChangeThatChangesNothingDoesNotFireTheTransitionListeners() {
        SessionTradingStateCache fresh = new SessionTradingStateCache();
        List<TradingState> fired = new ArrayList<>();
        fresh.addTransitionListener((id, state, reason, nanos) -> fired.add(state));

        fresh.updateFromPhaseChange(1, TradingState.HALTED, AuctionSubPhase.NONE, 0L, 1L);
        fresh.updateFromPhaseChange(1, TradingState.HALTED, AuctionSubPhase.NONE, 0L, 2L);
        fresh.updateFromPhaseChange(1, TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING, 0L, 3L);
        fresh.updateFromPhaseChange(1, TradingState.INTRADAY_AUCTION, AuctionSubPhase.UNCROSSING, 0L, 4L);

        assertThat(fired).containsExactly(TradingState.HALTED, TradingState.INTRADAY_AUCTION,
                TradingState.INTRADAY_AUCTION);
        assertThat(fresh.snapshot(1).updatedNanos()).as("the snapshot is still refreshed").isEqualTo(4L);
    }
}
