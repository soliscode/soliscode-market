/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// What the quantities on an order count: `QtyType (854)` (T-0483, Feature 040 Rule QT-1). A dialect
/// maps its own wire values to these; what a type means for an instrument is the platform's
/// (Rule OEP-5).
public enum OeQtyType {

    /// Units: shares, par or currency (FIX 0).
    UNITS,

    /// Contracts (FIX 1).
    CONTRACTS,

    /// Absent, or a value that is none of the others (FIX 2, units of measure per time unit,
    /// included); the view's raw value says which.
    UNKNOWN
}
