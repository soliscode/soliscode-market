/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// An order's side. A dialect maps its own wire values to and from these; the platform never sees
/// a wire value (F-040 / ADR-036, Rule DEC-2).
public enum OeSide {

    /// Buy.
    BUY,

    /// Sell.
    SELL,

    /// Sell short.
    SELL_SHORT,

    /// Sell short exempt.
    SELL_SHORT_EXEMPT,

    /// Absent, or a value that is none of the others.
    UNKNOWN
}
