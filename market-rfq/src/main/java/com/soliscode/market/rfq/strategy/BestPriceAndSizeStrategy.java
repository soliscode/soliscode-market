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

/// Ranks by price first, then by quantity (largest wins among equal prices).
///
/// T-0309: sorts with one comparator it keeps, the side and size cap set before each sort, and a
/// stable insertion sort ([QuoteSort]): ranking allocates nothing.
///
/// Thread safety: NOT thread-safe (the comparator's fields); one instance per RFQ engine, used on its
/// consumer thread only.
public class BestPriceAndSizeStrategy implements QuoteSelectionStrategy {

    private final PriceAndSizeOrder order = new PriceAndSizeOrder();

    /// Creates a best-price-and-size strategy instance.
    public BestPriceAndSizeStrategy() {}

    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side) {
        return rank(quotes, side, Long.MAX_VALUE);
    }

    /// T-0304: sizes compare as at most `sizeCap`, the quantity each quote would execute.
    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side, final long sizeCap) {
        order.buy = side == Side.BUY;
        order.sizeCap = sizeCap;
        QuoteSort.sort(quotes, order);
        return quotes;
    }

    /// The better price first, then the larger size (capped).
    private static final class PriceAndSizeOrder implements Comparator<Quote> {
        private boolean buy;
        private long sizeCap = Long.MAX_VALUE;

        @Override
        public int compare(final Quote a, final Quote b) {
            int priceCompare = buy
                ? Long.compare(a.askPrice(), b.askPrice())
                : Long.compare(b.bidPrice(), a.bidPrice());
            if (priceCompare != 0) {
                return priceCompare;
            }
            // T-0358: the size on the side ranked.
            Side side = buy ? Side.BUY : Side.SELL;
            return Long.compare(Math.min(b.quantity(side), sizeCap), Math.min(a.quantity(side), sizeCap)); // larger
        }
    }
}
