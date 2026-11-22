/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.spi;

/// Per-instrument trading-state value used by {@link MdSbeSecurityStateEvent}.
///
/// Maps 1:1 to the SBE wire `SecurityState` enum in `md-sbe-v1.xml`.
/// The dispatcher (M4) translates from the matching layer's internal
/// `TradingState` + `AuctionSubPhase` pair into this single-axis value.
public enum MdSbeSecurityState {
    /// Continuous trading is open for the instrument.
    TRADING,
    /// Trading is halted (e.g. circuit breaker or operator halt).
    HALTED,
    /// Trading is suspended pending a regulatory or operational event.
    SUSPENDED,
    /// Pre-open auction phase: orders accepted, no matching yet.
    AUCTION_PREOPEN,
    /// Opening auction phase: the opening uncrossing is being computed.
    AUCTION_OPENING,
    /// Closing auction phase: the closing uncrossing is being computed.
    AUCTION_CLOSING,
    /// The instrument is closed for trading.
    CLOSED
}
