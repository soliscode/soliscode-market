/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Reference price source used by CircuitBreakerMonitor to evaluate the volatility band.
/// Feature 016.
public enum CircuitBreakerReference {
    /// Use the price of the most recent auction uncrossing as the reference.
    LAST_AUCTION,
    /// Use the last CLOB trade price as the reference.
    LAST_TRADE
}
