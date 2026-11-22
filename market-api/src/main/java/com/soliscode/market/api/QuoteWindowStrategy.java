/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Determines when an RFQ quote-collection window should close.
///
/// Injected once at application startup. Strategy selection is a config-time
/// decision. Live strategy swap without restart is not supported in v1.
///
/// Thread safety: implementations must be safe for single-threaded access
/// within the RFQ consumer thread. No concurrent calls.
public interface QuoteWindowStrategy {

    /// Called when a new RFQ session opens. Returns the absolute epoch-millisecond
    /// deadline for the quote window, or `Long.MAX_VALUE` if the window has
    /// no time-based expiry (e.g. requester-controlled close).
    ///
    /// @param rfqId the RFQ identity
    /// @param instrumentId the instrument identity
    /// @param requestedExpiry requester-supplied deadline (epoch ms), or 0 if none
    ///
    /// @return the absolute epoch-millisecond deadline for the window
    long onRfqOpened(long rfqId, int instrumentId, long requestedExpiry);

    /// Called each time a quote is submitted to an open RFQ.
    /// Returns `true` if the window should close now.
    ///
    /// @param rfqId the RFQ identity
    /// @param quoteCount the number of quotes collected so far (including this one)
    ///
    /// @return `true` if the window should close immediately
    boolean onQuoteReceived(long rfqId, int quoteCount);

    /// T-0271: the RFQ has ended (executed, cancelled, expired or timed out): a strategy that
    /// keeps anything for it lets it go.
    ///
    /// @param rfqId the RFQ
    default void onRfqClosed(final long rfqId) {
        // nothing kept
    }
}
