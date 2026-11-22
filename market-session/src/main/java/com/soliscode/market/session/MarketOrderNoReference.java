/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// What a market order counts at against the notional limits when it has no reference price: no
/// collar bound or best opposite price, and no last trade or seeded previous close (T-0289).
/// `market.pre-trade.market-order-notional.no-reference`.
public enum MarketOrderNoReference {
    /// Refused while a notional limit applies, as real venues refuse a market order until a price
    /// exists. The default.
    REJECT,
    /// Counted at the instrument's max price, the most it can fill at; refused when the
    /// instrument has no max price.
    MAX_PRICE,
    /// Counted as 0: it passes the notional limits.
    ALLOW
}
