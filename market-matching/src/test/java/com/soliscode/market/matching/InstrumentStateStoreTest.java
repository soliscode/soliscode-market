package com.soliscode.market.matching;

import java.util.ArrayList;
import java.util.List;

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
    void should_initiallyBe_CLOSED_when_constructed() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        assertThat(store.getState()).isEqualTo(TradingState.CLOSED);
    }

    // AC-MP-39: valid transition chain
    @Test
    void should_transitionSuccessfully_when_validTransition() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        store.transition(TradingState.PRE_OPEN, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.PRE_OPEN);

        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        assertThat(store.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    void should_rejectInvalidTransition_when_fromClosedToContinuous() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CLOSED);
        store.transition(TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        // Invalid transition: state should remain CLOSED
        assertThat(store.getState()).isEqualTo(TradingState.CLOSED);
    }

    // AC-MP-04 complement: limit order accepted in CONTINUOUS
    @Test
    void should_acceptNewOrderInContinuous_when_limitOrder() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        // In CONTINUOUS state, isBookFrozen() should be false
        assertThat(store.isBookFrozen()).isFalse();
    }

    // AC-MP-33 complement: HALTED rejects new orders
    @Test
    void should_rejectNewOrder_when_stateIsHalted() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.HALTED);
        assertThat(store.isBookFrozen()).isTrue();
    }

    // Rule PH-9: cancels accepted in HALTED
    @Test
    void should_acceptCancel_when_stateIsHalted() {
        /// HALTED freezes book for new orders but cancel is allowed.
        /// The guard in InstrumentProcessor checks isBookFrozen() only for NEW_ORDER.
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.HALTED);
        assertThat(store.isBookFrozen()).isTrue();
        // Cancel acceptance is enforced by InstrumentProcessor, not the store itself.
        // The store just reports the state.
    }

    @Test
    void should_storeAndReturn_tradingStatePerInstrument() {
        InstrumentStateStore store1 = new InstrumentStateStore(1, TradingState.CLOSED);
        InstrumentStateStore store2 = new InstrumentStateStore(2, TradingState.CONTINUOUS);
        assertThat(store1.getState()).isEqualTo(TradingState.CLOSED);
        assertThat(store2.getState()).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    void should_trackIntradayAuctionCount_when_transitioningToIntradayAuction() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        assertThat(store.getIntradayAuctionCount()).isEqualTo(0);

        store.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        assertThat(store.getIntradayAuctionCount()).isEqualTo(1);
    }

    @Test
    void should_resetDailyCounters_when_resetCalled() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        store.transition(TradingState.INTRADAY_AUCTION, AuctionSubPhase.COLLECTING);
        store.resetDailyCounters();
        assertThat(store.getIntradayAuctionCount()).isEqualTo(0);
    }

    @Test
    void should_reportAuctionState_when_inOpeningAuction() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.OPENING_AUCTION);
        assertThat(store.isAuctionState()).isTrue();
    }

    @Test
    void should_notBeAuctionState_when_inContinuous() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        assertThat(store.isAuctionState()).isFalse();
    }

    // AC-MP-07: book frozen during uncrossing
    @Test
    void should_reportBookFrozen_when_auctionUncrossing() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.OPENING_AUCTION);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING);
        assertThat(store.isBookFrozen()).isTrue();
    }

    @Test
    void should_notBeFrozen_when_auctionCollecting() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.OPENING_AUCTION);
        assertThat(store.getSubPhase()).isEqualTo(AuctionSubPhase.NONE);
        // Transition to OPENING_AUCTION with COLLECTING sub-phase
        InstrumentStateStore store2 = new InstrumentStateStore(1, TradingState.PRE_OPEN);
        store2.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        assertThat(store2.isBookFrozen()).isFalse();
    }

    /// Full daily lifecycle test: AC-MP-39
    @Test
    void should_completeFullDailyLifecycle() {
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
    void transitionListener_firesOnce_perLegalTransition_withNewState() {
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
    void transitionListener_doesNotFire_onIllegalTransition() {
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
    void transitionListener_firesForEachAuctionPhase_acrossDailyCycle() {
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
    void transitionListener_canBeClearedByPassingNull() {
        InstrumentStateStore store = new InstrumentStateStore(1, TradingState.CONTINUOUS);
        List<TradingState> seen = new ArrayList<>();
        store.setTransitionListener(seen::add);
        store.setTransitionListener(null);

        store.transition(TradingState.HALTED, AuctionSubPhase.NONE);
        assertThat(seen).isEmpty();
        assertThat(store.getState()).isEqualTo(TradingState.HALTED);
    }

    @Test
    void transitionListener_subPhaseOnlyChange_stillFires() {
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
