/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq.strategy;

import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.VenueClock;

/// Window stays open until the requester sends a QuoteResponse or QuoteCancel.
/// A maximum timer still applies as a safety bound.
///
/// Thread safety: NOT thread-safe. Called from the RFQ consumer thread only.
public class RequesterControlledStrategy implements QuoteWindowStrategy {

    /// The venue clock (T-0218).
    private final VenueClock clock;

    private final long maxTimerSeconds;

    /// Creates a requester-controlled strategy with the given safety timer.
    ///
    /// @param maxTimerSecondsArg maximum window duration in seconds
    public RequesterControlledStrategy(final long maxTimerSecondsArg) {
        this(maxTimerSecondsArg, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param maxTimerSecondsArg see the constructor without a clock
    /// @param clockArg the venue clock
    public RequesterControlledStrategy(final long maxTimerSecondsArg, final VenueClock clockArg) {
        this.maxTimerSeconds = maxTimerSecondsArg;
        this.clock = clockArg;
    }

    @Override
    public long onRfqOpened(final long rfqId, final int instrumentId, final long requestedExpiry) {
        return clock.millis() + maxTimerSeconds * 1000;
    }

    @Override
    public boolean onQuoteReceived(final long rfqId, final int quoteCount) {
        return false; // requester controls close
    }
}
