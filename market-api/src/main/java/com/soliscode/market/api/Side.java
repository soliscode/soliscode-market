/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Order side discriminator.
public enum Side {
    /// Buy side (FIX tag 54 = '1').
    BUY(0),
    /// Sell side (FIX tag 54 = '2').
    SELL(1);

    private final int wireValue;

    Side(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this side.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
