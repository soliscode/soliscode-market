/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixoe.plugins.fix50sp2standard;

import java.util.Arrays;

import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.fixoe.spi.OeExecInst;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeSide;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;

/// FIX 5.0 SP2's codes, by their meaning in SP2 (Feature 040 §6.2), both ways. A value that is not
/// here is refused on a request, whatever it means in FIX 4.4 or to the venue.
final class Fix50Sp2Codes {

    private static final char UNDISCLOSED = '7';
    /// `OrdType (40)` by the venue's internal order type, 0 where there is none. Built once: a report
    /// allocates nothing, and `values()` makes a new array each time.
    private static final char[] ORD_TYPES = ordTypes();

    private Fix50Sp2Codes() {
    }

    /// The raw value a request view gives: a digit's number, or the character's code.
    static int raw(final char c) {
        return c >= '0' && c <= '9' ? c - '0' : c;
    }

    /// Short sales (5 and 6) are not taken until #493.
    static OeSide side(final char c) {
        return switch (c) {
            case '1' -> OeSide.BUY;
            case '2' -> OeSide.SELL;
            default -> OeSide.UNKNOWN;
        };
    }

    /// `M` and `C` are other order types in SP2, and `P` (pegged) is not taken until #479.
    static OeOrdType ordType(final char c) {
        return switch (c) {
            case '1' -> OeOrdType.MARKET;
            case '2' -> OeOrdType.LIMIT;
            case '3' -> OeOrdType.STOP;
            case '4' -> OeOrdType.STOP_LIMIT;
            default -> OeOrdType.UNKNOWN;
        };
    }

    /// At the close is 7. 5 is good till crossing, which the venue does not have.
    static OeTimeInForce timeInForce(final char c) {
        return switch (c) {
            case '0' -> OeTimeInForce.DAY;
            case '1' -> OeTimeInForce.GTC;
            case '2' -> OeTimeInForce.AT_THE_OPENING;
            case '3' -> OeTimeInForce.IOC;
            case '4' -> OeTimeInForce.FOK;
            case '6' -> OeTimeInForce.GTD;
            case '7' -> OeTimeInForce.AT_THE_CLOSE;
            default -> OeTimeInForce.UNKNOWN;
        };
    }

    /// Cancel if not best is `Z`. `d`, which the venue uses for it on FIX 4.4, is a peg.
    static OeExecInst execInst(final char c) {
        return switch (c) {
            case 'G' -> OeExecInst.ALL_OR_NONE;
            case '6' -> OeExecInst.PARTICIPATE_DONT_INITIATE;
            case 'E' -> OeExecInst.DO_NOT_INCREASE;
            case 'F' -> OeExecInst.DO_NOT_REDUCE;
            case 'S' -> OeExecInst.SUSPEND;
            case 'Z' -> OeExecInst.CANCEL_IF_NOT_BEST;
            default -> OeExecInst.UNKNOWN;
        };
    }

    /// The `ExecInst (18)` a report has for an instruction, 0 for [OeExecInst#UNKNOWN].
    static char execInst(final OeExecInst instruction) {
        return switch (instruction) {
            case ALL_OR_NONE -> 'G';
            case PARTICIPATE_DONT_INITIATE -> '6';
            case DO_NOT_INCREASE -> 'E';
            case DO_NOT_REDUCE -> 'F';
            case SUSPEND -> 'S';
            case CANCEL_IF_NOT_BEST -> 'Z';
            case UNKNOWN -> 0;
        };
    }

    /// The `TimeInForce (59)` a report has, 0 for [OeTimeInForce#UNKNOWN] (the field is left out).
    static char timeInForce(final OeTimeInForce tif) {
        return switch (tif) {
            case DAY -> '0';
            case GTC -> '1';
            case AT_THE_OPENING -> '2';
            case IOC -> '3';
            case FOK -> '4';
            case GTD -> '6';
            case AT_THE_CLOSE -> '7';
            case UNKNOWN -> 0;
        };
    }

    /// The `OrdType (40)` a report has for the venue's internal order type. An auction order is
    /// market or limit, with its time in force. An immediate-or-cancel or fill-or-kill market
    /// order has the market type.
    static char ordType(final int internal) {
        char c = internal >= 0 && internal < ORD_TYPES.length ? ORD_TYPES[internal] : 0;
        if (c == 0) {
            throw new IllegalArgumentException("no OrdType for the venue's order type " + internal);
        }
        return c;
    }

    private static char[] ordTypes() {
        char[] codes = new char[Arrays.stream(OrderType.values()).mapToInt(OrderType::wireValue).max().orElse(-1) + 1];
        for (final OrderType type : OrderType.values()) {
            codes[type.wireValue()] = switch (type) {
                case MARKET, MOO, MOC -> '1';
                case LIMIT, IOC, FOK, LOO, LOC -> '2';
                case STOP -> '3';
                case STOP_LIMIT -> '4';
            };
        }
        return codes;
    }

    /// The `Side (54)` a report has: the order's, or the request's when it is one SP2 could take,
    /// short sales included, and otherwise undisclosed (the user's decision).
    static char reportedSide(final int raw) {
        return switch (raw) {
            case 1, 2, 5, 6 -> (char) ('0' + raw);
            default -> UNDISCLOSED;
        };
    }
}
