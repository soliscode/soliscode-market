/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import com.soliscode.market.api.TradingState;
import com.soliscode.market.matching.InstrumentStateStore;

/// The shortest way from one trading state to another by transitions the matching layer's
/// table allows (T-0244, Feature 016 Rule PH-1).
///
/// The matching layer refuses a transition its table does not have. A caller that wants an
/// instrument in a given state from wherever it is (an operator's convenience, a test) asks
/// for the path and sends each step. For example, an opening auction call from continuous
/// trading goes `CONTINUOUS -> HALTED -> OPENING_AUCTION`, and pre-open from continuous
/// trading goes `CONTINUOUS -> CLOSED -> PRE_OPEN`.
///
/// Thread safety: stateless.
final class TransitionPath {

    private TransitionPath() {
    }

    /// The states to move through, in order, to get from `from` to `to`.
    ///
    /// @param from the state the instrument is in
    /// @param to the state wanted
    /// @return the steps, ending in `to`; just `to` if the table has the move directly, or if
    ///         `from` is `to`; empty if `to` cannot be reached
    static List<TradingState> between(final TradingState from, final TradingState to) {
        if (InstrumentStateStore.isLegalTransition(from, to)) {
            return List.of(to);
        }
        Map<TradingState, TradingState> cameFrom = new EnumMap<>(TradingState.class);
        ArrayDeque<TradingState> queue = new ArrayDeque<>();
        queue.add(from);
        cameFrom.put(from, from);
        while (!queue.isEmpty()) {
            TradingState at = queue.poll();
            for (final TradingState next : TradingState.values()) {
                if (next == at || cameFrom.containsKey(next) || !InstrumentStateStore.isLegalTransition(at, next)) {
                    continue;
                }
                cameFrom.put(next, at);
                if (next == to) {
                    List<TradingState> path = new ArrayList<>();
                    for (TradingState step = to; step != from; step = cameFrom.get(step)) {
                        path.add(step);
                    }
                    Collections.reverse(path);
                    return path;
                }
                queue.add(next);
            }
        }
        return List.of();
    }
}
