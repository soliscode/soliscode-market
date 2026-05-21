package com.soliscode.market.rfq.strategy;

import java.util.List;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.Side;

/// Ranks quotes by price only. For BUY RFQs, lowest ask wins.
/// For SELL RFQs, highest bid wins. Ties broken by submission time
/// (earlier quote wins -- index order in QuoteCollector).
///
/// Thread safety: stateless. Safe for single-threaded access from the RFQ consumer thread.
public class BestPriceStrategy implements QuoteSelectionStrategy {

    /// Creates a best-price strategy instance.
    public BestPriceStrategy() {}

    @Override
    public List<Quote> rank(final List<Quote> quotes, final Side side) {
        quotes.sort((a, b) -> {
            if (side == Side.BUY) {
                return Long.compare(a.askPrice(), b.askPrice()); // ascending ask (lowest wins)
            } else {
                return Long.compare(b.bidPrice(), a.bidPrice()); // descending bid (highest wins)
            }
        });
        return quotes;
    }
}
