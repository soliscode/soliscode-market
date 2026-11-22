/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// What to do with a market order when there is no opposing liquidity.
public enum MarketOrderNoLiquidity {
    /// Reject the market order immediately.
    REJECT,
    /// Cancel the market order (IOC-style).
    CANCEL,
    /// Convert the market order to a limit at the collar price.
    CONVERT_TO_LIMIT
}
