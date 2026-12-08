/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.Side;

/// Applies the active `QuoteSelectionStrategy` and prepares the ranked
/// quote list for presentation.
///
/// ACTIVE_TRADEABLE quotes are ranked first by the strategy.
/// ACTIVE_INDICATIVE quotes are appended after all tradeable quotes.
///
/// Thread safety: NOT thread-safe. Called from the RFQ consumer thread.
public class QuoteSelector {

    private final QuoteSelectionStrategy strategy;

    /// Creates a selector backed by the given strategy.
    ///
    /// @param strategyArg the quote selection strategy to apply
    public QuoteSelector(final QuoteSelectionStrategy strategyArg) {
        this.strategy = strategyArg;
    }

    /// ADR 066 (T-0614): the strategy, for the engine's snapshot ([RfqSnapshots]).
    ///
    /// @return the strategy
    QuoteSelectionStrategy strategy() {
        return strategy;
    }

    /// Ranks quotes from the collector and returns the ordered list.
    /// Tradeable quotes are ranked by strategy; indicative quotes are appended.
    ///
    /// @param collector the quote collector for the active RFQ session
    /// @param sideWireValue the RFQ side wire value (0=BUY, 1=SELL)
    ///
    /// @return ranked quote list (tradeable first, then indicative)
    public List<Quote> selectAndRank(final QuoteCollector collector, final int sideWireValue) {
        return selectAndRank(collector, sideWireValue, Long.MAX_VALUE);
    }

    /// As [#selectAndRank(QuoteCollector, int)], each quote's size counting as at most `sizeCap`,
    /// the quantity it would execute (T-0304, Feature 011 Rule TE-4).
    ///
    /// @param collector the quote collector for the active RFQ session
    /// @param sideWireValue the RFQ side wire value (0=BUY, 1=SELL)
    /// @param sizeCap the most of each quote's size that counts; `Long.MAX_VALUE` for no cap
    /// @return ranked quote list
    public List<Quote> selectAndRank(final QuoteCollector collector, final int sideWireValue, final long sizeCap) {
        Side side = (sideWireValue == 0) ? Side.BUY : Side.SELL;
        List<Quote> tradeable = collector.collectTradeableQuotes();
        return strategy.rank(tradeable, side, sizeCap);
    }
}
