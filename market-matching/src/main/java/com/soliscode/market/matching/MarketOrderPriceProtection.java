package com.soliscode.market.matching;

/// Price protection (collar) behavior for market orders.
public enum MarketOrderPriceProtection {
    /// No collar -- market orders may execute at any price.
    NONE,
    /// Apply a collar based on reference price and band width.
    COLLAR
}
