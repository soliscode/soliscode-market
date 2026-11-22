/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Peg order reference type. Feature 025.
///
/// Wire values are explicit and do not depend on ordinal position.
public enum PegType {
    /// No peg; standard limit or market order.
    NONE(0),
    /// Peg to the best bid price.
    BID_PEG(1),
    /// Peg to the best ask price.
    ASK_PEG(2),
    /// Peg to the midpoint of best bid and ask.
    MID_PEG(3),
    /// Peg to the market (opposite-side best price).
    MARKET_PEG(4),
    /// Peg to the most recent trade price (T-0065).
    /// Reference price is sourced from `LastTradePriceCache`; the order
    /// repriced whenever a new print occurs on the instrument.
    LAST_PEG(5);

    private static final PegType[] LOOKUP = new PegType[6];
    static {
        for (final PegType t : values()) {
            LOOKUP[t.wireValue()] = t;
        }
    }

    private final byte wireValue;

    PegType(final int wireValueArg) {
        this.wireValue = (byte) wireValueArg;
    }

    /// Returns the SBE wire value for this peg type.
    ///
    /// @return the wire value
    public byte wireValue() {
        return wireValue;
    }

    /// Lookup by wire value; returns `NONE` for out-of-range values. No allocation.
    ///
    /// @param b the wire value to look up
    /// @return the matching `PegType`, or `NONE`
    public static PegType fromWire(final byte b) {
        if (b >= 0 && b < LOOKUP.length) {
            return LOOKUP[b];
        }
        return NONE;
    }

    /// Returns true if this peg type is `NONE`.
    ///
    /// @return `true` if no peg is applied
    public boolean isNone() {
        return this == NONE;
    }
}
