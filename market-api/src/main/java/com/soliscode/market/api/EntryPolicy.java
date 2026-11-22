/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Venue-wide policy controlling whether auction-only order types
/// (MOO, LOO, MOC, LOC) can be submitted outside their auction window.
///
/// Configured via `market.matching.auction.entry-policy`.
/// See Feature 035 design and ADR 018.
public enum EntryPolicy {
    /// Equities-style. Auction-only orders are accepted only during the
    /// permitted phase (PRE_OPEN/OPENING_AUCTION-COLLECTING for opening,
    /// PRE_CLOSE/CLOSING_AUCTION-COLLECTING for closing). Submissions
    /// outside the window are rejected with OrdRejReason=4.
    STRICT,
    /// Futures-style. Auction-only orders are accepted at any time during
    /// the trading day and held in AuctionPendingQueue until the relevant
    /// cross. Unfilled residuals after the cross expire with ExecType=Expired.
    STAGED
}
