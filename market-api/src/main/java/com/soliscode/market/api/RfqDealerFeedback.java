/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0314 (RQ-14, Feature 011 design "What losing dealers learn"): what an RFQ's losing dealers are
/// told when it trades. Set per instrument, group or venue: `market.rfq.dealer-feedback`.
public enum RfqDealerFeedback {
    /// Each losing dealer with a live quote is told only that it was removed (QuoteStatusReport 6);
    /// one without a quote is told nothing.
    NONE,
    /// Each losing dealer is told it was done away (QuoteResponse 5) (the default).
    TRADED_AWAY,
    /// The cover dealer is told it was the cover (QuoteResponse 4), the others done away.
    COVER,
    /// As [#COVER], and each notice carries the traded price (Price 44).
    BEST;

    /// Whether losing dealers are told the RFQ traded elsewhere.
    ///
    /// @return `false` under [#NONE]
    public boolean toldDoneAway() {
        return this != NONE;
    }

    /// Whether the cover dealer is told it was the cover.
    ///
    /// @return `true` under [#COVER] and [#BEST]
    public boolean namesTheCover() {
        return this == COVER || this == BEST;
    }

    /// Whether the notices carry the traded price.
    ///
    /// @return `true` under [#BEST]
    public boolean givesThePrice() {
        return this == BEST;
    }
}
