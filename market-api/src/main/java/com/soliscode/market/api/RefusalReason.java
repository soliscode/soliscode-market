/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Why the matching engine refused a cancel or cancel/replace request (T-0219). Carried on the
/// [MatchingEvent] that reports the refusal, next to [MatchingEvent#refusedCommandType()].
///
/// A refusal leaves the order exactly as it was: nothing in the book changed. That is what
/// separates it from a rejected **new** order, whose event has no refused command type.
public enum RefusalReason {

    /// Not a refusal.
    NONE(0),
    /// The order is no longer open in the matching engine: filled, cancelled, expired, or
    /// never accepted. The request arrived too late.
    ORDER_NOT_OPEN(1),
    /// The instrument is inside an auction's cancel-freeze window.
    AUCTION_FREEZE(2),
    /// The book is frozen while an auction uncrosses.
    UNCROSSING(3),
    /// The cancel/replace would change the order's type.
    ORDER_TYPE_CHANGE(4),
    /// The cancel/replace's quantity is not above the quantity already filled.
    QUANTITY_NOT_ABOVE_FILLED(5),
    /// The instrument's trading state does not admit a cancel/replace (halted, suspended or an
    /// auction phase) and the venue is configured to gate replaces in that state.
    TRADING_STATE(6),
    /// The cancel/replace would open a new price level beyond the book's level limit.
    PRICE_LEVEL_LIMIT(7),
    /// Any other cause.
    OTHER(8),
    /// The venue has no free order slot for the instrument's book (T-0222).
    ORDER_CAPACITY(9),
    /// The order would have left the book crossed while matching was on: a venue fault, caught
    /// by the engine's crossed-book check and resolved by cancelling the order (T-0213).
    BOOK_INVARIANT(10),
    /// The matching shard's command numbers are past what a fill id holds (T-0511): the shard takes
    /// no order, cancel or replace any more, so that no trade id repeats.
    COMMAND_RANGE(11);

    private final int wireValue;

    RefusalReason(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the value carried on the wire and in the event log.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }

    /// Returns the reason for a wire value; an unknown value (written by a newer venue) is
    /// [#OTHER].
    ///
    /// @param wireValue the wire value
    /// @return the reason
    public static RefusalReason fromWire(final int wireValue) {
        for (final RefusalReason reason : values()) {
            if (reason.wireValue == wireValue) {
                return reason;
            }
        }
        return OTHER;
    }
}
