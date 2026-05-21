package com.soliscode.market.matching;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;

import static org.assertj.core.api.Assertions.assertThat;

/// F-035 / TT-2 — freeze-gate unit tests for `InstrumentStateStore`.
class InstrumentStateStoreFreezeTest {

    private static final long ONE_MILLI_NANOS = 1_000_000L;

    @Test
    void should_returnFalse_when_freezeMillisIsZero() {
        InstrumentStateStore store =
                new InstrumentStateStore(1, TradingState.OPENING_AUCTION, 0L, 0L);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        store.setAuctionUncrossDeadlineNanos(System.nanoTime() + 1_000_000_000L);
        assertThat(store.isNewOrderFrozen(System.nanoTime())).isFalse();
        assertThat(store.isCancelFrozen(System.nanoTime())).isFalse();
    }

    @Test
    void should_returnTrue_when_subPhaseIsUncrossing() {
        InstrumentStateStore store =
                new InstrumentStateStore(1, TradingState.OPENING_AUCTION, 0L, 0L);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.UNCROSSING);
        assertThat(store.isNewOrderFrozen(System.nanoTime())).isTrue();
        assertThat(store.isCancelFrozen(System.nanoTime())).isTrue();
    }

    @Test
    void should_returnTrue_when_collectingAndWithinFreezeWindow() {
        long now = 1_000_000_000L;
        long freezeWindow = 5 * ONE_MILLI_NANOS;
        InstrumentStateStore store =
                new InstrumentStateStore(1, TradingState.OPENING_AUCTION,
                                         freezeWindow, freezeWindow);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        // Deadline 3ms away — within 5ms freeze window
        store.setAuctionUncrossDeadlineNanos(now + 3 * ONE_MILLI_NANOS);
        assertThat(store.isNewOrderFrozen(now)).isTrue();
        assertThat(store.isCancelFrozen(now)).isTrue();
    }

    @Test
    void should_returnFalse_when_collectingAndOutsideFreezeWindow() {
        long now = 1_000_000_000L;
        long freezeWindow = 5 * ONE_MILLI_NANOS;
        InstrumentStateStore store =
                new InstrumentStateStore(1, TradingState.OPENING_AUCTION,
                                         freezeWindow, freezeWindow);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        // Deadline 100ms away — well outside the 5ms freeze window
        store.setAuctionUncrossDeadlineNanos(now + 100 * ONE_MILLI_NANOS);
        assertThat(store.isNewOrderFrozen(now)).isFalse();
        assertThat(store.isCancelFrozen(now)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"CONTINUOUS", "PRE_OPEN", "PRE_CLOSE", "POST_CLOSE"})
    void should_returnFalse_when_nonAuctionState(final String stateName) {
        TradingState state = TradingState.valueOf(stateName);
        long freezeWindow = 5 * ONE_MILLI_NANOS;
        InstrumentStateStore store =
                new InstrumentStateStore(1, state, freezeWindow, freezeWindow);
        // Deadline doesn't matter — non-auction states are never frozen
        store.setAuctionUncrossDeadlineNanos(System.nanoTime() + ONE_MILLI_NANOS);
        assertThat(store.isNewOrderFrozen(System.nanoTime())).isFalse();
        assertThat(store.isCancelFrozen(System.nanoTime())).isFalse();
    }

    @Test
    void should_returnTrueOnEdgeAtExactDeadline() {
        // Boundary test: when (deadline - now) == freezeWindow, gate fires
        // (the predicate is `<=`).
        long now = 1_000_000_000L;
        long freezeWindow = 5 * ONE_MILLI_NANOS;
        InstrumentStateStore store =
                new InstrumentStateStore(1, TradingState.OPENING_AUCTION,
                                         freezeWindow, freezeWindow);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        store.setAuctionUncrossDeadlineNanos(now + freezeWindow);
        assertThat(store.isNewOrderFrozen(now)).isTrue();
        assertThat(store.isCancelFrozen(now)).isTrue();
    }

    @Test
    void should_independentlyConfigureNewOrderAndCancelGates() {
        long now = 1_000_000_000L;
        InstrumentStateStore store =
                new InstrumentStateStore(1, TradingState.OPENING_AUCTION,
                                         /*newOrderFreezeNanos*/ 5 * ONE_MILLI_NANOS,
                                         /*cancelFreezeNanos*/   0L);
        store.transition(TradingState.OPENING_AUCTION, AuctionSubPhase.COLLECTING);
        store.setAuctionUncrossDeadlineNanos(now + 3 * ONE_MILLI_NANOS);
        // Within 5ms window — new-order gate fires
        assertThat(store.isNewOrderFrozen(now)).isTrue();
        // Cancel freeze disabled (0)
        assertThat(store.isCancelFrozen(now)).isFalse();
    }
}
