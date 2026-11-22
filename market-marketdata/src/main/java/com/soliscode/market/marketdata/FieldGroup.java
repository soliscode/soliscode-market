/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata;

/// Enum of optional field groups that can be included in market data snapshots.
public enum FieldGroup {

    /// Core bid/ask depth levels.
    DEPTH,

    /// Number of orders at each price level.
    ORDER_COUNT,

    /// Last trade price and quantity.
    LAST_TRADE,

    /// Current trading status (halted, open, etc.).
    TRADING_STATUS,

    /// Session statistics (high, low, open, close, volume).
    SESSION_STATS
}
