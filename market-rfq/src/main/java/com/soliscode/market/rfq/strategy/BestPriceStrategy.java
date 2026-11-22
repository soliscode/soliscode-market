/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import java.util.Comparator;
import java.util.List;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.Side;

/// Ranks quotes by price only. For BUY RFQs, lowest ask wins.
/// For SELL RFQs, highest bid wins. Ties broken by submission time
/// (earlier quote wins -- index order in QuoteCollector).
///
/// T-0309: sorts with one comparator it keeps, the side set before each sort, and a stable insertion
/// sort ([QuoteSort]): ranking allocates nothing.
///
/// Thread safety: NOT thread-safe (the comparator's side); one instance per RFQ engine, used on its
/// consumer thread only.
public class BestPriceStrategy implements QuoteSelectionStrategy {

    private final PriceOrder order = new PriceOrder();

    /// Creates a best-price strategy instance.
    public BestPriceStrategy() {}

    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side) {
        order.buy = side == Side.BUY;
        QuoteSort.sort(quotes, order);
        return quotes;
    }

    /// Ascending ask for a buy (lowest wins), descending bid for a sell (highest wins).
    private static final class PriceOrder implements Comparator<Quote> {
        private boolean buy;

        @Override
        public int compare(final Quote a, final Quote b) {
            return buy ? Long.compare(a.askPrice(), b.askPrice()) : Long.compare(b.bidPrice(), a.bidPrice());
        }
    }
}
