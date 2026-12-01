/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

/// What a mass cancel's `Symbol (55)`, `SecurityID (48)` and `SecurityIDSource (22)` name (Feature 040
/// Rules MC-3 and MC-5).
public enum MassCancelInstrument {
    /// None of the three is in the request.
    NONE,

    /// One instrument that the venue knows.
    KNOWN,

    /// Only what the venue does not know.
    UNKNOWN,

    /// A pair that is another instrument's than the symbol, or an unknown pair with a known symbol.
    CONFLICTING,

    /// An incomplete pair, or a source the venue does not take.
    BADLY_NAMED
}
