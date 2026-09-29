package com.soliscode.market.session;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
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
    void should_returnClosed_whenStateNotSet() {
        assertThat(cache.getState(1)).isEqualTo(TradingState.CLOSED);
    }

    @Test
    void should_returnSetState_afterSetState() {
        cache.setState(1, TradingState.CONTINUOUS);
        assertThat(cache.getState(1)).isEqualTo(TradingState.CONTINUOUS);
    }

    @Test
    void should_updateState_whenSetCalledTwice() {
        cache.setState(1, TradingState.CONTINUOUS);
        cache.setState(1, TradingState.HALTED);
        assertThat(cache.getState(1)).isEqualTo(TradingState.HALTED);
    }

    @Test
    void should_isolatePerInstrument() {
        cache.setState(1, TradingState.CONTINUOUS);
        cache.setState(2, TradingState.HALTED);
        assertThat(cache.getState(1)).isEqualTo(TradingState.CONTINUOUS);
        assertThat(cache.getState(2)).isEqualTo(TradingState.HALTED);
    }

    @Test
    void should_beVisibleFromDifferentThread() throws Exception {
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
    void should_setAndGetCircuitBreaker() {
        assertThat(cache.isCircuitBreakerTriggered(1)).isFalse();
        cache.setCircuitBreaker(1, true);
        assertThat(cache.isCircuitBreakerTriggered(1)).isTrue();
        cache.setCircuitBreaker(1, false);
        assertThat(cache.isCircuitBreakerTriggered(1)).isFalse();
    }

    // ----- Feature 035 (Chunk 3): PhaseSnapshot extensions -----

    @Test
    void should_returnLatestSubPhase_when_phaseChangeReceived() {
        cache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, 0L, 100L);
        assertThat(cache.getSubPhase(1)).isEqualTo(AuctionSubPhase.COLLECTING);

        cache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.UNCROSSING, 0L, 200L);
        assertThat(cache.getSubPhase(1)).isEqualTo(AuctionSubPhase.UNCROSSING);
    }

    @Test
    void should_returnUncrossDeadline_when_phaseChangeReceived() {
        cache.updateFromPhaseChange(1, TradingState.OPENING_AUCTION,
                AuctionSubPhase.COLLECTING, 1234L, 100L);

        assertThat(cache.getAuctionUncrossDeadlineNanos(1)).isEqualTo(1234L);
    }

    @Test
    void should_returnNoneSubPhase_when_notYetSet() {
        assertThat(cache.getSubPhase(99)).isEqualTo(AuctionSubPhase.NONE);
    }

    @Test
    void should_returnZeroDeadline_when_notYetSet() {
        assertThat(cache.getAuctionUncrossDeadlineNanos(99)).isZero();
    }

    @Test
    void should_returnSnapshot_with_state_subPhase_deadline() {
        cache.updateFromPhaseChange(7, TradingState.CLOSING_AUCTION,
                AuctionSubPhase.COLLECTING, 5_555L, 999L);

        SessionTradingStateCache.PhaseSnapshot snap = cache.snapshot(7);

        assertThat(snap.state()).isEqualTo(TradingState.CLOSING_AUCTION);
        assertThat(snap.subPhase()).isEqualTo(AuctionSubPhase.COLLECTING);
        assertThat(snap.auctionUncrossDeadlineNanos()).isEqualTo(5_555L);
        assertThat(snap.updatedNanos()).isEqualTo(999L);
    }

    @Test
    void should_preserveSubPhase_when_setStateCalledAfterPhaseChange() {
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
    void should_fireTransitionListener_onSetState() {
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
    void should_fireTransitionListener_onUpdateFromPhaseChange() {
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
    void should_fanOutTransitionToMultipleListeners() {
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
    void phaseChangeThatChangesNothing_doesNotFireTheTransitionListeners() {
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
