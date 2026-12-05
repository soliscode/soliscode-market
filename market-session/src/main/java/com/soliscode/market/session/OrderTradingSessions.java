/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeNewOrderView;
import com.soliscode.market.api.fixoe.spi.OeOrdType;
import com.soliscode.market.api.fixoe.spi.OeTimeInForce;

/// Which trading sessions an order is for, the `NoTradingSessions (386)` group of `TradingSessionID (336)`
/// and `TradingSessionSubID (625)` (T-0485, Feature 040 §6.6 and Rule TS-1): the time in force the order
/// trades with, or the reason it is refused. The venue runs one session, `1` (Day). One entry at most is
/// taken; its 336 must be `1` when present, and its 625, when present, must be `2` (the opening auction,
/// so the order trades at the opening) or `4` (the closing auction, so at the close), with a time in force
/// of Day or that auction's own, and not on a pegged order (#582). Every other value and every other shape of
/// the group is refused. Both fields are strings, so a value is taken only as sent. Nothing of the group is kept.
///
/// An order without the group costs three reads and allocates nothing. Not thread-safe: one per
/// translator, read by its one thread straight after [#refused].
final class OrderTradingSessions {

    /// The text of a refusal for the group's shape.
    static final String SHAPE_REFUSAL = "One trading session entry is supported: NoTradingSessions (386) 1 with one"
            + " TradingSessionID (336) and TradingSessionSubID (625) at most";

    private static final int MAX_NUM_IN_GROUP_DIGITS = 3;

    private String refusal = "";

    /// Returns whether an order has any of the group's fields.
    ///
    /// @param a the request
    /// @return whether 386, 336 or 625 came
    static boolean present(final OeNewOrderView a) {
        return a.noTradingSessionsCount() > 0 || a.tradingSessionIdCount() > 0 || a.tradingSessionSubIdCount() > 0;
    }

    /// The time in force a `NewOrderSingle` trades with: the one it states, or the auction's its 625 names.
    ///
    /// @param a the request
    /// @return the time in force
    static OeTimeInForce newOrderTif(final OeNewOrderView a) {
        return effective(a, statedNewOrderTif(a));
    }

    /// The `TimeInForce (59)` a `NewOrderSingle` states, Day when absent.
    ///
    /// @param a the request
    /// @return the time in force it states
    static OeTimeInForce statedNewOrderTif(final OeNewOrderView a) {
        return a.hasTimeInForce() ? a.timeInForce() : OeTimeInForce.DAY;
    }

    /// Says whether an order is refused for its group. One without the group is not.
    ///
    /// @param a the request
    /// @param stated the time in force the request has: its own `TimeInForce (59)`, Day when it states none
    ///        on a new order, the order's on a replace that states none
    /// @return `true` when the order is refused, with [#refusal]; its cause is always
    ///         `RejectCause.UNSUPPORTED_TRADING_SESSION`
    boolean refused(final OeNewOrderView a, final OeTimeInForce stated) {
        if (!present(a)) {
            return false;
        }
        if (!shapeAccepted(a)) {
            refusal = SHAPE_REFUSAL;
            return true;
        }
        if (a.tradingSessionIdCount() == 1 && !isDay(a.rawTradingSessionId())) {
            refusal = "Unsupported TradingSessionID (336) value " + a.rawTradingSessionId()
                    + "; the venue's session is 1";
            return true;
        }
        if (a.tradingSessionSubIdCount() == 1) {
            OeTimeInForce auction = auction(a.rawTradingSessionSubId());
            if (auction == null) {
                refusal = "Unsupported TradingSessionSubID (625) value " + a.rawTradingSessionSubId();
                return true;
            }
            if (a.orderType() == OeOrdType.PEGGED || a.hasPegPriceType()) {
                refusal = "TradingSessionSubID (625) " + a.rawTradingSessionSubId()
                        + " does not apply to a pegged order";
                return true;
            }
            if (stated != OeTimeInForce.DAY && stated != auction) {
                refusal = "TradingSessionSubID (625) " + a.rawTradingSessionSubId() + " does not fit TimeInForce (59) "
                        + name(stated);
                return true;
            }
        }
        return false;
    }

    /// Returns the time in force an order trades with: the auction's for an order whose 625 names one, the
    /// one it states otherwise. Called only for an order [#refused] took, or one without the group.
    ///
    /// @param a the request
    /// @param stated the time in force the request states (see [#refused])
    /// @return the time in force it trades with
    static OeTimeInForce effective(final OeNewOrderView a, final OeTimeInForce stated) {
        if (a.tradingSessionSubIdCount() != 1) {
            return stated;
        }
        OeTimeInForce auction = auction(a.rawTradingSessionSubId());
        return auction != null ? auction : stated;
    }

    /// {@return the text of the last refusal}
    String refusal() {
        return refusal;
    }

    /// One 386 that is `0` with no entry, or `1` with one entry: at most one 336 and one 625, at least one of
    /// them, in place after the 386. 386 is a FIX `NumInGroup`, so leading zeros are allowed.
    private static boolean shapeAccepted(final OeNewOrderView a) {
        int ids = a.tradingSessionIdCount();
        int subs = a.tradingSessionSubIdCount();
        if (a.noTradingSessionsCount() != 1 || ids > 1 || subs > 1 || !a.tradingSessionsInPlace()) {
            return false;
        }
        int entries = numInGroup(a.rawNoTradingSessions());
        return entries == 0 ? ids + subs == 0 : entries == 1 && ids + subs >= 1;
    }

    /// The value of a `NumInGroup` as sent, or -1 when it is not one to three digits.
    private static int numInGroup(final CharSequence raw) {
        int length = raw.length();
        if (length == 0 || length > MAX_NUM_IN_GROUP_DIGITS) {
            return -1;
        }
        int value = 0;
        for (int i = 0; i < length; i++) {
            char c = raw.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            value = value * 10 + (c - '0');
        }
        return value;
    }

    /// A time in force's name, for a refusal's text: its value differs between the dialects (#337).
    private static String name(final OeTimeInForce tif) {
        return switch (tif) {
            case DAY -> "Day";
            case GTC -> "Good Till Cancel";
            case AT_THE_OPENING -> "At the Opening";
            case IOC -> "Immediate or Cancel";
            case FOK -> "Fill or Kill";
            case GTD -> "Good Till Date";
            case AT_THE_CLOSE -> "At the Close";
            case UNKNOWN -> "of an unsupported value";
        };
    }

    private static boolean isDay(final CharSequence raw) {
        return raw.length() == 1 && raw.charAt(0) == '1';
    }

    /// The time in force of the auction a 625 names, or `null` when the venue has no order for it alone.
    private static @Nullable OeTimeInForce auction(final CharSequence raw) {
        if (raw.length() != 1) {
            return null;
        }
        return switch (raw.charAt(0)) {
            case '2' -> OeTimeInForce.AT_THE_OPENING;
            case '4' -> OeTimeInForce.AT_THE_CLOSE;
            default -> null;
        };
    }
}
