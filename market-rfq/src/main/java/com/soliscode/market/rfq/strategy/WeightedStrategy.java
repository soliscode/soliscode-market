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

/// Configurable weighted ranking combining price and size.
/// Score = priceWeight * normalizedPrice + sizeWeight * normalizedSize.
/// Higher score wins.
///
/// T-0309: sorts with one comparator it keeps, the side, size cap and the quotes' bounds set before
/// each sort, and a stable insertion sort ([QuoteSort]): ranking allocates nothing.
///
/// Thread safety: NOT thread-safe (the comparator's fields); one instance per RFQ engine, used on its
/// consumer thread only.
public class WeightedStrategy implements QuoteSelectionStrategy {

    private final double priceWeight;
    private final double sizeWeight;
    private final ScoreOrder order = new ScoreOrder();

    /// Creates a weighted strategy with the given score weights.
    ///
    /// @param priceWeightArg weight applied to normalized price
    /// @param sizeWeightArg weight applied to normalized size
    public WeightedStrategy(final double priceWeightArg, final double sizeWeightArg) {
        this.priceWeight = priceWeightArg;
        this.sizeWeight = sizeWeightArg;
    }

    /// ADR 066 (T-0614): the weight on price, for the engine's snapshot.
    ///
    /// @return the weight
    public double priceWeight() {
        return priceWeight;
    }

    /// ADR 066: the weight on size, for the engine's snapshot.
    ///
    /// @return the weight
    public double sizeWeight() {
        return sizeWeight;
    }

    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side) {
        return rank(quotes, side, Long.MAX_VALUE);
    }

    /// T-0304: each quote's size counts as at most `sizeCap`, the quantity it would execute.
    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side, final long sizeCap) {
        if (quotes.isEmpty()) {
            return quotes;
        }
        boolean buy = side == Side.BUY;

        // Find min/max price for normalization
        long minPrice = Long.MAX_VALUE;
        long maxPrice = Long.MIN_VALUE;
        long minQty = Long.MAX_VALUE;
        long maxQty = Long.MIN_VALUE;

        int n = quotes.size();
        for (int i = 0; i < n; i++) {
            Quote q = quotes.get(i);
            long price = buy ? q.askPrice() : q.bidPrice();
            if (price < minPrice) {
                minPrice = price;
            }
            if (price > maxPrice) {
                maxPrice = price;
            }
            long qty = Math.min(q.quantity(side), sizeCap); // T-0358: the size on the side ranked
            if (qty < minQty) {
                minQty = qty;
            }
            if (qty > maxQty) {
                maxQty = qty;
            }
        }

        order.buy = buy;
        order.sizeCap = sizeCap;
        order.minP = minPrice;
        order.priceRange = maxPrice - minPrice;
        order.minQ = minQty;
        order.qtyRange = maxQty - minQty;
        QuoteSort.sort(quotes, order);
        return quotes;
    }

    /// The higher score first.
    private final class ScoreOrder implements Comparator<Quote> {
        private boolean buy;
        private long sizeCap = Long.MAX_VALUE;
        private long minP;
        private long priceRange;
        private long minQ;
        private long qtyRange;

        @Override
        public int compare(final Quote a, final Quote b) {
            return Double.compare(score(b), score(a)); // descending (higher score wins)
        }

        private double score(final Quote q) {
            long price = buy ? q.askPrice() : q.bidPrice();
            // For BUY: lower price is better -> invert normalization
            double normalizedPrice = (priceRange == 0) ? 1.0
                : buy
                    ? 1.0 - (double) (price - minP) / priceRange
                    : (double) (price - minP) / priceRange;
            double normalizedQty = (qtyRange == 0) ? 1.0
                : (double) (Math.min(q.quantity(buy ? Side.BUY : Side.SELL), sizeCap) - minQ) / qtyRange;
            return priceWeight * normalizedPrice + sizeWeight * normalizedQty;
        }
    }
}
