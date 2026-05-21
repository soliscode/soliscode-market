package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.QuoteWindowStrategy;

/// Single-dealer mode. Closes immediately on first quote or pass.
///
/// Thread safety: NOT thread-safe. Called from the RFQ consumer thread only.
public class FirstResponseStrategy implements QuoteWindowStrategy {

    private final long maxTimerSeconds;

    /// Creates a first-response strategy with the given safety timer.
    ///
    /// @param maxTimerSecondsArg maximum window duration in seconds
    public FirstResponseStrategy(final long maxTimerSecondsArg) {
        this.maxTimerSeconds = maxTimerSecondsArg;
    }

    @Override
    public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
        return System.currentTimeMillis() + maxTimerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(final long rfqId, final int quoteCount) {
        return true; // close on first response
    }
}
