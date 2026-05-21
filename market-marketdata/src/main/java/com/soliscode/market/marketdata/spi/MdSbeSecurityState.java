package com.soliscode.market.marketdata.spi;

/// Per-instrument trading-state value used by {@link MdSbeSecurityStateEvent}.
///
/// Maps 1:1 to the SBE wire `SecurityState` enum in `md-sbe-v1.xml`.
/// The dispatcher (M4) translates from the matching layer's internal
/// `TradingState` + `AuctionSubPhase` pair into this single-axis value.
public enum MdSbeSecurityState {
    TRADING,
    HALTED,
    SUSPENDED,
    AUCTION_PREOPEN,
    AUCTION_OPENING,
    AUCTION_CLOSING,
    CLOSED
}
