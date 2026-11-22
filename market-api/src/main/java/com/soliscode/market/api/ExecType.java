/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Execution type for MatchingEvent. SBE wire values 0-6 are sequential for encoding efficiency.
/// Translation to FIX 4.4 wire values happens in ExecutionReportBuilder in market-session.
public enum ExecType {
    /// New order acknowledged (FIX 4.4: '0').
    NEW(0),
    /// Partial fill (FIX 4.4: 'F', leavesQty > 0).
    PARTIAL_FILL(1),
    /// Full fill (FIX 4.4: 'F', leavesQty = 0).
    FILL(2),
    /// Order cancelled (FIX 4.4: '4', SBE wire value 3).
    CANCELLED(3),
    /// Order rejected (FIX 4.4: '8', SBE wire value 4).
    REJECTED(4),
    /// Order replaced (FIX 4.4: '5').
    REPLACE(5),
    /// Order expired (FIX 4.4: 'C').
    EXPIRED(6),
    /// Trade bust cancel (FIX 4.4: 'H').
    BUST_CANCEL(7),
    /// Trade bust correction (FIX 4.4: 'G').
    BUST_CORRECT(8);

    private final int wireValue;

    ExecType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this exec type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }
}
