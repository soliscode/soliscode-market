/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test;

import java.util.List;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.matching.MatchingInstruments;

/// Puts an instrument back into continuous trading after a test that moved the venue clock, by
/// transitions the matching layer's table allows (T-0244).
///
/// A test that ran the clock across a close leaves the instrument `CLOSED`, or in `PRE_OPEN`
/// after the end-of-day run. Neither leads straight to every other state: `CLOSED` leads only
/// to `PRE_OPEN`. The matching layer refuses a transition its table does not allow, so the way
/// back has to be a path the table has.
public final class TradingStateRestore {

    private TradingStateRestore() {
    }

    /// Sends the transitions that take `instrument` from the state the matching layer holds for
    /// it to `CONTINUOUS`. Does nothing if it is there already.
    ///
    /// @param scheduler the venue's trading scheduler
    /// @param matching the venue's matching instruments: the state that the table is checked against
    /// @param instrument the instrument
    public static void toContinuous(final TradingScheduler scheduler, final MatchingInstruments matching,
            final int instrument) {
        TradingState from = matching.tradingState(instrument);
        if (from == null) {
            return;
        }
        for (final TradingState step : pathToContinuous(from)) {
            scheduler.transition(instrument, step, AuctionSubPhase.NONE);
        }
    }

    /// The states to pass through, in order, from `from` to `CONTINUOUS`.
    ///
    /// @param from the state the instrument is in
    /// @return the path, ending in `CONTINUOUS`; empty if `from` is `CONTINUOUS`
    public static List<TradingState> pathToContinuous(final TradingState from) {
        return switch (from) {
            case CONTINUOUS -> List.of();
            case CLOSED -> List.of(TradingState.PRE_OPEN, TradingState.CONTINUOUS);
            case POST_CLOSE -> List.of(TradingState.CLOSED, TradingState.PRE_OPEN, TradingState.CONTINUOUS);
            case PRE_CLOSE, CLOSING_AUCTION -> List.of(TradingState.HALTED, TradingState.CONTINUOUS);
            case PRE_OPEN, OPENING_AUCTION, INTRADAY_AUCTION, HALTED, SUSPENDED -> List.of(TradingState.CONTINUOUS);
        };
    }
}
