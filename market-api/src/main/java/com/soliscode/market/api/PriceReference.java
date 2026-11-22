/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// A price-reference event sent from the matching layer to the session layer on the same
/// per-session SPSC as ExecReport events. Discriminated by eventType=3.
///
/// Carries best bid/ask for pre-trade price-band validation in BestPriceCache.
public interface PriceReference {

    /// The payload-level event type discriminator; always 3 for PriceReference.
    ///
    /// @return the event type wire value
    int eventType();

    /// Integer instrument identifier.
    ///
    /// @return the instrument ID
    int instrumentId();

    /// Best bid price; fixed-point x 10,000; 0 if no bids.
    ///
    /// @return the best bid price, or 0
    long bestBidPrice();

    /// Best ask price; fixed-point x 10,000; 0 if no asks.
    ///
    /// @return the best ask price, or 0
    long bestAskPrice();
}
