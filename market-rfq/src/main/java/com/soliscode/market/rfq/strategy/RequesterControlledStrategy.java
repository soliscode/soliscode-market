package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.QuoteWindowStrategy;

/// Window stays open until the requester sends a QuoteResponse or QuoteCancel.
/// A maximum timer still applies as a safety bound.
///
/// Thread safety: NOT thread-safe. Called from the RFQ consumer thread only.
public class RequesterControlledStrategy implements QuoteWindowStrategy {

    private final long maxTimerSeconds;

    /// Creates a requester-controlled strategy with the given safety timer.
    ///
    /// @param maxTimerSecondsArg maximum window duration in seconds
    public RequesterControlledStrategy(final long maxTimerSecondsArg) {
        this.maxTimerSeconds = maxTimerSecondsArg;
    }

    @Override
    public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
        return System.currentTimeMillis() + maxTimerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(final long rfqId, final int quoteCount) {
        return false; // requester controls close
    }
}
