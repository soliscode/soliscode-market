package com.soliscode.market.rfq.strategy;

import java.util.List;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.Side;

/// Ranks by price first, then by quantity (largest wins among equal prices).
///
/// Thread safety: stateless. Safe for single-threaded access from the RFQ consumer thread.
public class BestPriceAndSizeStrategy implements QuoteSelectionStrategy {

    /// Creates a best-price-and-size strategy instance.
    public BestPriceAndSizeStrategy() {}

    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side) {
        return rank(quotes, side, Long.MAX_VALUE);
    }

    /// T-0304: sizes compare as at most `sizeCap`, the quantity each quote would execute.
    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side, final long sizeCap) {
        quotes.sort((a, b) -> {
            long pa = (side == Side.BUY) ? a.askPrice() : a.bidPrice();
            long pb = (side == Side.BUY) ? b.askPrice() : b.bidPrice();
            int priceCompare = (side == Side.BUY)
                ? Long.compare(pa, pb)
                : Long.compare(pb, pa);
            if (priceCompare != 0) {
                return priceCompare;
            }
            return Long.compare(Math.min(b.quantity(), sizeCap), Math.min(a.quantity(), sizeCap)); // larger wins
        });
        return quotes;
    }
}
