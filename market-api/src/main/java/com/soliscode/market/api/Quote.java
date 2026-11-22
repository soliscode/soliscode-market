/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// A dealer quote within an RFQ session. Used by QuoteSelectionStrategy.
///
/// This is a value holder passed to strategy implementations. The concrete
/// mutable implementation lives in market-rfq (QuoteEntry). This interface allows
/// market-api strategies to operate without a compile-time dependency on market-rfq.
public interface Quote {

    /// Quote identity.
    ///
    /// @return the quote ID
    long quoteId();

    /// The dealer's id (its session's, or its dealer id); never sent to the requester (T-0313 names firms).
    ///
    /// @return the dealer session ID
    int dealerSessionId();

    /// Bid price; fixed-point x 10,000; 0 if not quoted.
    ///
    /// @return the bid price, or 0
    long bidPrice();

    /// Ask price; fixed-point x 10,000; 0 if not quoted.
    ///
    /// @return the ask price, or 0
    long askPrice();

    /// Quoted quantity.
    ///
    /// @return the quantity
    long quantity();

    /// T-0358 (Feature 011 Rule TE-4): the size on the side a requester taking `side` trades against,
    /// the quote's offer for a buy and its bid for a sell; by default [#quantity()]. Ranking by size
    /// ranks on it.
    ///
    /// @param side the side the requester takes
    /// @return the quantity on that side
    default long quantity(final Side side) {
        return quantity();
    }

    /// Quote type: 0=Indicative, 1=Tradeable.
    ///
    /// @return the quote type
    int quoteType();

    /// Quote expiry epoch milliseconds; `Long.MAX_VALUE` if no expiry.
    ///
    /// @return the expiry timestamp in epoch milliseconds
    long validUntilEpochMs();
}
