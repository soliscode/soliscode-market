/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.matching.InstrumentStateStore;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0244 — the shortest way between two trading states by transitions the table allows.
@Tag("unit")
class TransitionPathTest {

    @Test
    @DisplayName("a move the table has is one step")
    void aMoveTheTableHasIsOneStep() {
        assertThat(TransitionPath.between(TradingState.CONTINUOUS, TradingState.PRE_CLOSE))
                .containsExactly(TradingState.PRE_CLOSE);
        assertThat(TransitionPath.between(TradingState.CLOSED, TradingState.PRE_OPEN))
                .containsExactly(TradingState.PRE_OPEN);
        assertThat(TransitionPath.between(TradingState.CONTINUOUS, TradingState.CONTINUOUS))
                .as("staying is a move the table has").containsExactly(TradingState.CONTINUOUS);
    }

    @Test
    @DisplayName("a move it does not have goes by the shortest allowed way")
    void aMoveItDoesNotHaveGoesByTheShortestAllowedWay() {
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
    @DisplayName("every state can be reached from every other and each step is allowed")
    void everyStateCanBeReachedFromEveryOtherAndEachStepIsAllowed() {
        for (final TradingState from : TradingState.values()) {
            for (final TradingState to : TradingState.values()) {
                List<TradingState> path = TransitionPath.between(from, to);
                assertThat(path).as("%s to %s", from, to).isNotEmpty().endsWith(to);
                TradingState at = from;
                for (final TradingState step : path) {
                    assertThat(InstrumentStateStore.isLegalTransition(at, step))
                            .as("%s to %s: step %s -> %s", from, to, at, step).isTrue();
                    at = step;
                }
            }
        }
    }
}
