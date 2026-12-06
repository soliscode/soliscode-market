/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// A firm-wide limit that has breach levels (T-0587, ADR 059). A [CommandType#BREACH_LEVEL]
/// carries it in `side` as [#wireValue].
public enum BreachLimit {
    /// N-2F: the firm's open exposure.
    FIRM_OPEN_EXPOSURE(1),
    /// R-2's firm layer: the firm's resting orders.
    FIRM_RESTING_ORDERS(2);

    private final int wireValue;

    BreachLimit(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the wire value. `0` is reserved for "not set".
    ///
    /// @return the wire value in `[1, 2]`
    public int wireValue() {
        return wireValue;
    }

    /// Inverse of [#wireValue].
    ///
    /// @param wire a wire value
    /// @return the limit, or `null` if unrecognised
    public static @Nullable BreachLimit fromWireValue(final long wire) {
        if (wire == 1) {
            return FIRM_OPEN_EXPOSURE;
        } else if (wire == 2) {
            return FIRM_RESTING_ORDERS;
        }
        return null;
    }
}
