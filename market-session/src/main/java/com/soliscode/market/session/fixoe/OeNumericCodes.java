/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe;

import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;

/// The numbers FIX 4.4 and FIXP read for an order's codes, and their types (a letter is its character
/// code). The venue's own time in force has the same numbers. FIX 5.0 SP2 does not use these: some of
/// its values have other meanings.
public final class OeNumericCodes {

    private static final int BUY = 1;

    private OeNumericCodes() {
    }

    /// Returns a side's type.
    ///
    /// @param code the number
    /// @return the side
    public static OeSide side(final int code) {
        return switch (code) {
            case BUY -> OeSide.BUY;
            case 2 -> OeSide.SELL;
            case 5 -> OeSide.SELL_SHORT;
            case 6 -> OeSide.SELL_SHORT_EXEMPT;
            default -> OeSide.UNKNOWN;
        };
    }

    /// Returns an order type's type.
    ///
    /// @param code the number, or a letter's character code
    /// @return the order type
    public static OeOrdType ordType(final int code) {
        return switch (code) {
            case 1 -> OeOrdType.MARKET;
            case 2 -> OeOrdType.LIMIT;
            case 3 -> OeOrdType.STOP;
            case 4 -> OeOrdType.STOP_LIMIT;
            case 'M' -> OeOrdType.MARKET_ON_OPEN;
            case 'C' -> OeOrdType.MARKET_ON_CLOSE;
            case 'P' -> OeOrdType.PEGGED;
            default -> OeOrdType.UNKNOWN;
        };
    }

    /// Returns a time in force's type.
    ///
    /// @param code the number, or the venue's own
    /// @return the time in force
    public static OeTimeInForce timeInForce(final int code) {
        return switch (code) {
            case 0 -> OeTimeInForce.DAY;
            case 1 -> OeTimeInForce.GTC;
            case 2 -> OeTimeInForce.AT_THE_OPENING;
            case 3 -> OeTimeInForce.IOC;
            case 4 -> OeTimeInForce.FOK;
            case 5 -> OeTimeInForce.AT_THE_CLOSE;
            case 6 -> OeTimeInForce.GTD;
            default -> OeTimeInForce.UNKNOWN;
        };
    }

    /// Returns the venue's own number for a time in force. One with no type keeps the number its
    /// dialect read, for the venue's checks to refuse.
    ///
    /// @param timeInForce the time in force
    /// @param raw what its dialect read
    /// @return the venue's number
    public static int venueTimeInForce(final OeTimeInForce timeInForce, final int raw) {
        return switch (timeInForce) {
            case DAY -> 0;
            case GTC -> 1;
            case AT_THE_OPENING -> 2;
            case IOC -> 3;
            case FOK -> 4;
            case AT_THE_CLOSE -> 5;
            case GTD -> 6;
            case UNKNOWN -> raw;
        };
    }

    /// Returns the `Side (54)` FIX 4.4 and FIXP write: the raw value when it is a digit from 1 to 9,
    /// and otherwise buy, because a report must have one.
    ///
    /// @param raw the report's raw side
    /// @return the value to write
    public static int reportedSide(final int raw) {
        return raw >= BUY && raw <= 9 ? raw : BUY;
    }
}
