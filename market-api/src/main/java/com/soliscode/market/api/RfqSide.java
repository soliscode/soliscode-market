/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Extended side enum for RFQ, which supports two-sided quotes.
public enum RfqSide {
    /// Buy side (FIX tag 54 = '1').
    BUY(0),
    /// Sell side (FIX tag 54 = '2').
    SELL(1),
    /// Two-sided indicative RFQ.
    TWO_WAY(2);

    private final int wireValue;

    RfqSide(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this RFQ side.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
