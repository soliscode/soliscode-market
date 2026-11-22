/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// T-0361 (Feature 011 design "Timers set by the requester and the dealer"): whether a dealer's
/// quote may stay good after the RFQ's quoting closes. Set per instrument, group or venue:
/// `market.rfq.quote-life`.
public enum RfqQuoteLife {
    /// A quote's ValidUntilTime (62) may fall after quoting closes: the quote ends at it, or with the
    /// RFQ if that comes first (the default).
    PAST_CLOSE,
    /// A quote's ValidUntilTime after quoting's close is refused (Rule Q-S-6 as before T-0361).
    END_AT_CLOSE;

    /// Whether a ValidUntilTime after quoting's close is refused while quoting is open.
    ///
    /// @return `true` under [#END_AT_CLOSE]
    public boolean endsAtClose() {
        return this == END_AT_CLOSE;
    }
}
