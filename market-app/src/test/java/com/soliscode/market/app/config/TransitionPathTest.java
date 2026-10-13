package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.matching.InstrumentStateStore;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0244 — the shortest way between two trading states by transitions the table allows.
@Tag("unit")
class TransitionPathTest {

    @Test
    void aMoveTheTableHas_isOneStep() {
        assertThat(TransitionPath.between(TradingState.CONTINUOUS, TradingState.PRE_CLOSE))
                .containsExactly(TradingState.PRE_CLOSE);
        assertThat(TransitionPath.between(TradingState.CLOSED, TradingState.PRE_OPEN))
                .containsExactly(TradingState.PRE_OPEN);
        assertThat(TransitionPath.between(TradingState.CONTINUOUS, TradingState.CONTINUOUS))
                .as("staying is a move the table has").containsExactly(TradingState.CONTINUOUS);
    }

    @Test
    void aMoveItDoesNotHave_goesByTheShortestAllowedWay() {
        assertThat(TransitionPath.between(TradingState.CLOSED, TradingState.CONTINUOUS))
                .containsExactly(TradingState.PRE_OPEN, TradingState.CONTINUOUS);
        assertThat(TransitionPath.between(TradingState.CONTINUOUS, TradingState.PRE_OPEN))
                .containsExactly(TradingState.CLOSED, TradingState.PRE_OPEN);
        assertThat(TransitionPath.between(TradingState.CONTINUOUS, TradingState.OPENING_AUCTION))
                .containsExactly(TradingState.HALTED, TradingState.OPENING_AUCTION);
        assertThat(TransitionPath.between(TradingState.PRE_CLOSE, TradingState.CONTINUOUS))
                .containsExactly(TradingState.HALTED, TradingState.CONTINUOUS);
    }

    @Test
    void everyState_canBeReachedFromEveryOther_andEachStepIsAllowed() {
        for (TradingState from : TradingState.values()) {
            for (TradingState to : TradingState.values()) {
                List<TradingState> path = TransitionPath.between(from, to);
                assertThat(path).as("%s to %s", from, to).isNotEmpty().endsWith(to);
                TradingState at = from;
                for (TradingState step : path) {
                    assertThat(InstrumentStateStore.isLegalTransition(at, step))
                            .as("%s to %s: step %s -> %s", from, to, at, step).isTrue();
                    at = step;
                }
            }
        }
    }
}
