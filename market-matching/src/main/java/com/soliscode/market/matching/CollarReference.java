/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Reference price source for the market-order price collar.
public enum CollarReference {
    /// Use the last trade price as the collar reference.
    LAST_TRADE,
    /// Use the best opposite-side price as the collar reference.
    BEST_OPPOSITE,
    /// Reject the order if no reference price is available.
    REJECT
}
