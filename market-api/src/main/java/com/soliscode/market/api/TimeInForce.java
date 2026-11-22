/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Time-in-force specification for orders.
///
/// Wire values match FIX 4.4 tag 59 values. Wire value 2 is `OPG`
/// (At The Opening). There is no pre-existing internal use of wire
/// value 2 — IOC is always `TimeInForce.IOC(3)`. Callers must use enum
/// constants, not numeric literals.
public enum TimeInForce {
    /// Day order, cancelled at end of trading day (FIX tag 59 = '0').
    DAY(0),
    /// Good-till-cancelled (FIX tag 59 = '1').
    GTC(1),
    /// At The Opening — auction TIF; participates in the opening cross
    /// (FIX tag 59 = '2').
    OPG(2),
    /// Immediate-or-cancel (FIX tag 59 = '3').
    IOC(3),
    /// Fill-or-kill (FIX tag 59 = '4').
    FOK(4),
    /// At The Close — auction TIF; participates in the closing cross
    /// (FIX tag 59 = '5').
    CLO(5),
    /// Good-till-date (FIX tag 59 = '6').
    GTD(6);

    private final int wireValue;

    TimeInForce(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this time-in-force.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
