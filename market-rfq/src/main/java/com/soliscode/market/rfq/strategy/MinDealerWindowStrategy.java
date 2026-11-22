/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.VenueClock;

/// Closes when `minDealerCount` tradeable quotes are received.
/// A timer acts as the outer bound.
///
/// Thread safety: NOT thread-safe. Called from the RFQ consumer thread only.
public class MinDealerWindowStrategy implements QuoteWindowStrategy {

    /// The venue clock (T-0218).
    private final VenueClock clock;

    private final int minDealerCount;
    private final long timerSeconds;

    /// Creates a min-dealer window strategy.
    ///
    /// @param minDealerCountArg minimum tradeable quotes to close the window
    /// @param timerSecondsArg outer-bound timer duration in seconds
    public MinDealerWindowStrategy(final int minDealerCountArg, final long timerSecondsArg) {
        this(minDealerCountArg, timerSecondsArg, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param minDealerCountArg see the constructor without a clock
    /// @param timerSecondsArg see the constructor without a clock
    /// @param clockArg the venue clock
    public MinDealerWindowStrategy(final int minDealerCountArg, final long timerSecondsArg, final VenueClock clockArg) {
        this.minDealerCount = minDealerCountArg;
        this.timerSeconds = timerSecondsArg;
        this.clock = clockArg;
    }

    @Override
    public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
        return clock.millis() + timerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(final long rfqId, final int quoteCount) {
        return quoteCount >= minDealerCount;
    }
}
