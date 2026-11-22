/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// What an instrument's price is a price of, for its notional (T-0289).
///
/// - [#PER_UNIT]: the price of one unit of quantity; notional = quantity × price × multiplier.
///   Equities, futures with a multiplier.
/// - [#PERCENT_OF_PAR]: a percentage of face value, with the quantity in face value; notional =
///   quantity × price × multiplier / 100. U.S. Treasuries and most bonds: $1,000,000 face at 99.5
///   is $995,000.
public enum PriceBasis {
    /// The price of one unit of quantity.
    PER_UNIT,
    /// A percentage of face value; the quantity is face value.
    PERCENT_OF_PAR
}
