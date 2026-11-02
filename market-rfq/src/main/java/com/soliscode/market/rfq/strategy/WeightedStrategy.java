package com.soliscode.market.rfq.strategy;

import java.util.List;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.Side;

/// Configurable weighted ranking combining price and size.
/// Score = priceWeight * normalizedPrice + sizeWeight * normalizedSize.
/// Higher score wins.
///
/// Thread safety: stateless after construction. Safe for single-threaded access.
public class WeightedStrategy implements QuoteSelectionStrategy {

    private final double priceWeight;
    private final double sizeWeight;

    /// Creates a weighted strategy with the given score weights.
    ///
    /// @param priceWeightArg weight applied to normalized price
    /// @param sizeWeightArg weight applied to normalized size
    public WeightedStrategy(final double priceWeightArg, final double sizeWeightArg) {
        this.priceWeight = priceWeightArg;
        this.sizeWeight = sizeWeightArg;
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

        // Find min/max price for normalization
        long minPrice = Long.MAX_VALUE;
        long maxPrice = Long.MIN_VALUE;
        long minQty = Long.MAX_VALUE;
        long maxQty = Long.MIN_VALUE;

        for (Quote q : quotes) {
            long price = (side == Side.BUY) ? q.askPrice() : q.bidPrice();
            if (price < minPrice) {
                minPrice = price;
            }
            if (price > maxPrice) {
                maxPrice = price;
            }
            long qty = Math.min(q.quantity(), sizeCap);
            if (qty < minQty) {
                minQty = qty;
            }
            if (qty > maxQty) {
                maxQty = qty;
            }
        }

        final long minP = minPrice;
        final long maxP = maxPrice;
        final long minQ = minQty;
        final long maxQ = maxQty;
        final long priceRange = maxP - minP;
        final long qtyRange = maxQ - minQ;

        quotes.sort((a, b) -> {
            double scoreA = computeScore(a, side, minP, priceRange, minQ, qtyRange, sizeCap);
            double scoreB = computeScore(b, side, minP, priceRange, minQ, qtyRange, sizeCap);
            return Double.compare(scoreB, scoreA); // descending (higher score wins)
        });

        return quotes;
    }

    private double computeScore(final Quote q, final Side side,
                                final long minP, final long priceRange,
                                final long minQ, final long qtyRange, final long sizeCap) {
        long price = (side == Side.BUY) ? q.askPrice() : q.bidPrice();
        // For BUY: lower price is better -> invert normalization
        double normalizedPrice = (priceRange == 0) ? 1.0 :
            (side == Side.BUY)
                ? 1.0 - (double)(price - minP) / priceRange
                : (double)(price - minP) / priceRange;
        double normalizedQty = (qtyRange == 0) ? 1.0 :
            (double)(Math.min(q.quantity(), sizeCap) - minQ) / qtyRange;
        return priceWeight * normalizedPrice + sizeWeight * normalizedQty;
    }
}
