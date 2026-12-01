/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// A request's order type. A dialect maps its own wire values to these, so a value that means one
/// thing in a dialect is never taken for another (F-040 / ADR-036, Rule DEC-2).
public enum OeOrdType {

    /// Market.
    MARKET,

    /// Limit.
    LIMIT,

    /// Stop.
    STOP,

    /// Stop limit.
    STOP_LIMIT,

    /// Market on open, as a value of its own (with the opening time in force).
    MARKET_ON_OPEN,

    /// Market on close, as a value of its own (with the closing time in force).
    MARKET_ON_CLOSE,

    /// Pegged.
    PEGGED,

    /// Absent, or a value that is none of the others.
    UNKNOWN
}
