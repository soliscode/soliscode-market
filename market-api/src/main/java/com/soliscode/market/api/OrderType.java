/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

/// Order type discriminator. SBE wire values 0-9.
public enum OrderType {
    /// Limit order (FIX OrdType '2').
    LIMIT(0),
    /// Market order (FIX OrdType '1').
    MARKET(1),
    /// Immediate-or-cancel (FIX OrdType '2' with TimeInForce IOC).
    IOC(2),
    /// Fill-or-kill (FIX OrdType '2' with TimeInForce FOK).
    FOK(3),
    /// Stop order (FIX OrdType '3').
    STOP(4),
    /// Stop-limit order (FIX OrdType '4').
    STOP_LIMIT(5),
    /// Market-On-Open auction order. Participates only in the opening
    /// auction uncross at the determined opening price; carries no
    /// participant-supplied limit. Pairs with `TimeInForce.OPG`.
    MOO(6),
    /// Limit-On-Open auction order. Participates only in the opening
    /// auction uncross subject to its limit price. Pairs with
    /// `TimeInForce.OPG`.
    LOO(7),
    /// Market-On-Close auction order. Participates only in the closing
    /// auction uncross at the determined closing price; carries no
    /// participant-supplied limit. Pairs with `TimeInForce.CLO`.
    MOC(8),
    /// Limit-On-Close auction order. Participates only in the closing
    /// auction uncross subject to its limit price. Pairs with
    /// `TimeInForce.CLO`.
    LOC(9);

    private final int wireValue;

    OrderType(final int wireValueArg) {
        this.wireValue = wireValueArg;
    }

    /// Returns the SBE wire value for this order type.
    ///
    /// @return the wire value
    public int wireValue() {
        return wireValue;
    }

    /// Whether this order type requires a participant-supplied limit price.
    ///
    /// Centralises the price-required predicate so the F-035 OrdType/TIF
    /// coherence check, the F-016 auction strategy effective-price helper,
    /// and the F-004 pre-trade validation rules P-1/P-2/P-3 all consult the
    /// same source. Returns `false` for order types whose execution price
    /// is determined by the market or by an auction uncross
    /// (`MARKET`, `STOP`, `MOO`, `MOC`); returns `true` for order types that
    /// must carry an explicit limit price (`LIMIT`, `IOC`, `FOK`,
    /// `STOP_LIMIT`, `LOO`, `LOC`).
    ///
    /// @return `true` if a participant limit price is required, `false` otherwise
    public boolean requiresParticipantPrice() {
        return switch (this) {
            case MARKET, STOP, MOO, MOC -> false;
            case LIMIT, IOC, FOK, STOP_LIMIT, LOO, LOC -> true;
        };
    }

    /// Returns the order-type class a participant sees for a domain order type (T-0219):
    /// market, stop, stop-limit, or limit for everything else (limit, IOC, FOK, the auction
    /// types). It is the type an execution report shows, and a cancel/replace may not move an
    /// order from one class to another.
    ///
    /// @param wireValue a domain order type wire value
    /// @return the wire value of [#MARKET], [#STOP], [#STOP_LIMIT] or [#LIMIT]
    public static int reportedClass(final int wireValue) {
        if (wireValue == MARKET.wireValue() || wireValue == STOP.wireValue()
                || wireValue == STOP_LIMIT.wireValue()) {
            return wireValue;
        }
        return LIMIT.wireValue();
    }
}
