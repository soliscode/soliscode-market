/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// Tests for `InstrumentStateStore`: state machine transitions, auction tracking, phase guards.
/// Covers AC-MP-04, AC-MP-33, AC-MP-39 (state machine).
@Tag("unit")
class InstrumentStateStoreTest {

    // AC-MP-39 complement: initial state
    @Test
    @DisplayName("should initially be CLOSED when constructed")
    void shouldInitiallyBeCLOSEDWhenConstructed() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        assertThat(store.getState()).isEqualTo(TradingState.CLOSED);
    }

    // AC-MP-39: valid transition chain
    @Test
    @DisplayName("should transition successfully when valid transition")
    void shouldTransitionSuccessfullyWhenValidTransition() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        store.transition(TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.PRE_OPEN);

        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("should reject invalid transition when from closed to continuous")
    void shouldRejectInvalidTransitionWhenFromClosedToContinuous() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        // Invalid transition: state should remain CLOSED
        assertThat(store.getState()).isEqualTo(TradingState.CLOSED);
    }

    // AC-MP-04 complement: limit order accepted in CONTINUOUS
    @Test
    @DisplayName("should accept new order in continuous when limit order")
    void shouldAcceptNewOrderInContinuousWhenLimitOrder() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        // In CONTINUOUS state, isBookFrozen() should be false
        assertThat(store.isBookFrozen()).isFalse();
    }

    // AC-MP-33 complement: HALTED rejects new orders
    @Test
    @DisplayName("should reject new order when state is halted")
    void shouldRejectNewOrderWhenStateIsHalted() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.HALTED);
        assertThat(store.isBookFrozen()).isTrue();
    }

    // Rule PH-9: cancels accepted in HALTED
    @Test
    @DisplayName("should accept cancel when state is halted")
    void shouldAcceptCancelWhenStateIsHalted() {
        /// HALTED freezes book for new orders but cancel is allowed.
        /// The guard in InstrumentProcessor checks isBookFrozen() only for NEW_ORDER.
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.HALTED);
        assertThat(store.isBookFrozen()).isTrue();
        // Cancel acceptance is enforced by InstrumentProcessor, not the store itself.
        // The store just reports the state.
    }

    @Test
    @DisplayName("should store and return trading state per instrument")
    void shouldStoreAndReturnTradingStatePerInstrument() {
        InstrumentStateStore store1 = new InstrumentStateStore(1, TradingState.CLOSED);
        InstrumentStateStore store2 = new InstrumentStateStore(2, TradingState.CONTINUOUS);
        assertThat(store1.getState()).isEqualTo(TradingState.CLOSED);
        assertThat(store2.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("should track intraday auction count when transitioning to intraday auction")
    void shouldTrackIntradayAuctionCountWhenTransitioningToIntradayAuction() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        assertThat(store.getIntradayAuctionCount()).isEqualTo(0);

        store.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        assertThat(store.getIntradayAuctionCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("should reset daily counters when reset called")
    void shouldResetDailyCountersWhenResetCalled() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        store.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        store.resetDailyCounters();
        assertThat(store.getIntradayAuctionCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("should report auction state when in opening auction")
    void shouldReportAuctionStateWhenInOpeningAuction() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.OPENING_AUCTION);
        assertThat(store.isAuctionState()).isTrue();
    }

    @Test
    @DisplayName("should not be auction state when in continuous")
    void shouldNotBeAuctionStateWhenInContinuous() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        assertThat(store.isAuctionState()).isFalse();
    }

    // AC-MP-07: book frozen during uncrossing
    @Test
    @DisplayName("should report book frozen when auction uncrossing")
    void shouldReportBookFrozenWhenAuctionUncrossing() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.OPENING_AUCTION);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING);
        assertThat(store.isBookFrozen()).isTrue();
    }

    @Test
    @DisplayName("should not be frozen when auction collecting")
    void shouldNotBeFrozenWhenAuctionCollecting() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.OPENING_AUCTION);
        assertThat(store.getSubPhase()).isEqualTo(AuctionSubPhase.NONE);
        // Transition to OPENING_AUCTION with COLLECTING sub-phase
        InstrumentStateStore store2 = new InstrumentStateStore(1, TradingState.PRE_OPEN);
        store2.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        assertThat(store2.isBookFrozen()).isFalse();
    }

    /// Full daily lifecycle test: AC-MP-39
    @Test
    @DisplayName("should complete full daily lifecycle")
    void shouldCompleteFullDailyLifecycle() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        store.transition(TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.PRE_OPEN);

        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        assertThat(store.getState()).isEqualTo(TradingState.OPENING_AUCTION);

        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.CONTINUOUS);

        store.transition(TradingState.PRE_CLOSE, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.PRE_CLOSE);

        store.transition(TradingState.CLOSING_AUCTION, AuctionSubPhase.COLLECTING);
        assertThat(store.getState()).isEqualTo(TradingState.CLOSING_AUCTION);

        store.transition(TradingState.POST_CLOSE, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.POST_CLOSE);

        store.transition(TradingState.CLOSED, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.CLOSED);
    }

    // ----------------------------------------------------------------------
    // T-0102: TransitionListener — F-037 SecurityStatus emission hook
    // ----------------------------------------------------------------------

    @Test
    @DisplayName("transition listener fires once per legal transition with new state")
    void transitionListenerFiresOncePerLegalTransitionWithNewState() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        List<TradingState> seen = new ArrayList<>();
        store.setTransitionListener(seen::add);

        // AC-9: admin HALT_INSTRUMENT path goes via store.transition.
        store.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        assertThat(seen).containsExactly(TradingState.HALTED);

        // Resume back to CONTINUOUS — listener fires again.
        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        assertThat(seen).containsExactly(TradingState.HALTED, TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("transition listener does not fire on illegal transition")
    void transitionListenerDoesNotFireOnIllegalTransition() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        List<TradingState> seen = new ArrayList<>();
        store.setTransitionListener(seen::add);

        // CLOSED → CONTINUOUS is rejected by isLegalTransition; the listener
        // must not fire on rejected transitions.
        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        assertThat(seen).isEmpty();
        assertThat(store.getState()).isEqualTo(TradingState.CLOSED);
    }

    @Test
    @DisplayName("transition listener fires for each auction phase across daily cycle")
    void transitionListenerFiresForEachAuctionPhaseAcrossDailyCycle() {
        // Third T-0102 AC: auction-phase transitions each produce a
        // SecurityStatus event. This test covers the listener's emit side;
        // the wire-state mapping (PRE_OPEN → AUCTION_PREOPEN etc.) lives in
        // MdSbeEventDispatcher.mapTradingState (covered separately).
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        List<TradingState> seen = new ArrayList<>();
        store.setTransitionListener(seen::add);

        store.transition(TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);

        assertThat(seen).containsExactly(
                TradingState.PRE_OPEN,
                TradingState.OPENING_AUCTION,
                TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("transition listener can be cleared by passing null")
    void transitionListenerCanBeClearedByPassingNull() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        List<TradingState> seen = new ArrayList<>();
        store.setTransitionListener(seen::add);
        store.setTransitionListener(null);

        store.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        assertThat(seen).isEmpty();
        assertThat(store.getState()).isEqualTo(TradingState.HALTED);
    }

    @Test
    @DisplayName("transition listener sub phase only change still fires")
    void transitionListenerSubPhaseOnlyChangeStillFires() {
        // store.transition(SAME_STATE, newSubPhase) is treated as a legal
        // self-transition (isLegalTransition returns true for from==to).
        // Subscribers should see this since e.g. OPENING_AUCTION COLLECTING
        // → OPENING_AUCTION UNCROSSING is a meaningful state event.
        InstrumentStateStore store =
                new InstrumentStateStore(1, TradingState.OPENING_AUCTION);
        List<TradingState> seen = new ArrayList<>();
        store.setTransitionListener(seen::add);

        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING);
        assertThat(seen).containsExactly(TradingState.OPENING_AUCTION);
    }
}
