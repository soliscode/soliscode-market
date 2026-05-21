package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.QuoteWindowStrategy;

/// Closes when `minDealerCount` tradeable quotes are received.
/// A timer acts as the outer bound.
///
/// Thread safety: NOT thread-safe. Called from the RFQ consumer thread only.
public class MinDealerWindowStrategy implements QuoteWindowStrategy {

    private final int minDealerCount;
    private final long timerSeconds;

    /// Creates a min-dealer window strategy.
    ///
    /// @param minDealerCountArg minimum tradeable quotes to close the window
    /// @param timerSecondsArg outer-bound timer duration in seconds
    public MinDealerWindowStrategy(final int minDealerCountArg, final long timerSecondsArg) {
        this.minDealerCount = minDealerCountArg;
        this.timerSeconds = timerSecondsArg;
    }

    @Override
    public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
        return System.currentTimeMillis() + timerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(final long rfqId, final int quoteCount) {
        return quoteCount >= minDealerCount;
    }
}
