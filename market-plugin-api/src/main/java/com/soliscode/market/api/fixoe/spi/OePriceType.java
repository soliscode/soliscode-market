/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// What the prices on an order mean: `PriceType (423)` (T-0482, Feature 040 Rule PT-1). A dialect
/// maps its own wire values to these; what a type means for an instrument is the platform's
/// (Rule OEP-5).
public enum OePriceType {

    /// A percentage of par (FIX 1).
    PERCENTAGE,

    /// The price of one unit (FIX 2).
    PER_UNIT,

    /// Percentage points below par (FIX 4).
    DISCOUNT,

    /// Percentage points over par (FIX 5).
    PREMIUM,

    /// Absent, or a value that is none of the others; the view's raw value says which.
    UNKNOWN
}
