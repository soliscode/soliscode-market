/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// Per-instrument lifecycle state maintained by InstrumentStateStore in the matching layer
/// and cached in SessionTradingStateCache in the session layer. Feature 016.
public enum TradingState {
    /// Market is closed; no orders accepted.
    CLOSED,
    /// Pre-open phase before the opening auction.
    PRE_OPEN,
    /// Opening auction is in progress.
    OPENING_AUCTION,
    /// Continuous trading (normal CLOB matching).
    CONTINUOUS,
    /// Intraday auction is in progress.
    INTRADAY_AUCTION,
    /// Pre-close phase before the closing auction.
    PRE_CLOSE,
    /// Closing auction is in progress.
    CLOSING_AUCTION,
    /// Post-close phase after the closing auction.
    POST_CLOSE,
    /// Trading halted by admin action.
    HALTED,
    /// Instrument suspended by admin action.
    SUSPENDED;

    /// Returns true when incoming limit orders immediately sweep the opposite book.
    /// False in all auction-collecting and pre-open phases.
    ///
    /// @return `true` when continuous matching is active in this state
    public boolean matchingActive() {
        return this == CONTINUOUS || this == POST_CLOSE;
    }

    /// Returns true when limit orders may rest in the book for later execution.
    /// False for CLOSED, HALTED, and SUSPENDED where all order entry is blocked.
    ///
    /// @return `true` when limit orders may rest in the book in this state
    public boolean acceptsLimitOrders() {
        return this != CLOSED && this != HALTED && this != SUSPENDED;
    }

    /// Returns true when the book is frozen by an operator action (not schedule-driven).
    /// Note: UNCROSSING sub-phase freeze is tracked separately in InstrumentStateStore.
    ///
    /// @return `true` when an operator action (HALT/SUSPEND) has frozen the book
    public boolean bookFrozen() {
        return this == HALTED || this == SUSPENDED;
    }

    /// Stable wire encoding of this trading state. Used by `SnapshotWriter`
    /// and the admin/scheduler signal that carries a trading-state payload.
    /// Decoupling the wire value from `Enum#ordinal` keeps the snapshot
    /// format stable when new states are inserted in the middle of this
    /// declaration.
    ///
    /// @return wire value in `[0, 9]`
    public int wireValue() {
        return switch (this) {
            case CLOSED            -> 0;
            case PRE_OPEN          -> 1;
            case OPENING_AUCTION   -> 2;
            case CONTINUOUS        -> 3;
            case INTRADAY_AUCTION  -> 4;
            case PRE_CLOSE         -> 5;
            case CLOSING_AUCTION   -> 6;
            case POST_CLOSE        -> 7;
            case HALTED            -> 8;
            case SUSPENDED         -> 9;
        };
    }

    /// Inverse of [#wireValue]. Returns `null` when the wire value does
    /// not correspond to any state.
    ///
    /// @param wire wire value previously produced by [#wireValue]
    /// @return matching state, or `null` if unrecognised
    public static @Nullable TradingState fromWireValue(final int wire) {
        return switch (wire) {
            case 0 -> CLOSED;
            case 1 -> PRE_OPEN;
            case 2 -> OPENING_AUCTION;
            case 3 -> CONTINUOUS;
            case 4 -> INTRADAY_AUCTION;
            case 5 -> PRE_CLOSE;
            case 6 -> CLOSING_AUCTION;
            case 7 -> POST_CLOSE;
            case 8 -> HALTED;
            case 9 -> SUSPENDED;
            default -> null;
        };
    }
}
