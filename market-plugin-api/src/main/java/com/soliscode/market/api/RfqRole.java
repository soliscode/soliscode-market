/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.NullMarked;

/// T-0301 (Feature 011 Rule RF-PR): what a session may do in RFQ. A requester asks for quotes
/// and acts on them (QuoteRequest, QuoteResponse); a dealer quotes (Quote, QuoteCancel, and
/// QuoteRequestReject to decline). `BOTH`, the default, may do either.
@NullMarked
public enum RfqRole {
    /// May open RFQs and accept, counter or pass on their quotes; may not quote.
    REQUESTER,
    /// May quote on the RFQs it is invited to; may not open RFQs.
    DEALER,
    /// May do either.
    BOTH;

    /// Whether the role may open an RFQ and respond to its quotes.
    ///
    /// @return `true` for `REQUESTER` and `BOTH`
    public boolean mayRequest() {
        return this != DEALER;
    }

    /// Whether the role may quote, withdraw quotes, and be invited to quote.
    ///
    /// @return `true` for `DEALER` and `BOTH`
    public boolean mayQuote() {
        return this != REQUESTER;
    }
}
