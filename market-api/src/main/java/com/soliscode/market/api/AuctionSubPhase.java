/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Discriminates phases within OPENING_AUCTION, INTRADAY_AUCTION, and CLOSING_AUCTION states.
/// Feature 016.
public enum AuctionSubPhase {
    /// Order collection phase: the book is open for order submission.
    COLLECTING,
    /// Uncrossing phase: the auction price is being computed and fills applied.
    UNCROSSING,
    /// Not in an auction state; sub-phase is irrelevant.
    NONE;

    /// Stable wire encoding of this sub-phase. Used by the scheduler signal
    /// that carries an `AuctionSubPhase` payload via the `STATE_TRANSITION`
    /// command (encoded as `wireValue() + 1` so `0` reserves "not set").
    ///
    /// @return wire value in `[0, 2]`
    public int wireValue() {
        return switch (this) {
            case COLLECTING -> 0;
            case UNCROSSING -> 1;
            case NONE       -> 2;
        };
    }

    /// Inverse of [#wireValue]. Returns `null` when the wire value does
    /// not correspond to any sub-phase.
    ///
    /// @param wire wire value previously produced by [#wireValue]
    /// @return matching sub-phase, or `null` if unrecognised
    public static @Nullable AuctionSubPhase fromWireValue(final int wire) {
        return switch (wire) {
            case 0 -> COLLECTING;
            case 1 -> UNCROSSING;
            case 2 -> NONE;
            default -> null;
        };
    }
}
