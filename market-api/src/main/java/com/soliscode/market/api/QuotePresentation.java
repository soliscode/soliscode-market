/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// When an RFQ's requester is shown the dealers' quotes (T-0303, api-contracts "RFQ over FIX 4.4",
/// Presentation). Set per instrument, group or venue: `market.rfq.quote-presentation`.
public enum QuotePresentation {
    /// Each quote is shown as it arrives and can be accepted at once (the default).
    LIVE,
    /// All live quotes are shown together when quoting closes, and none can be accepted before.
    SEALED
}
