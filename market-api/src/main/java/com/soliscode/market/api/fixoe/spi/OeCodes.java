/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// The **canonical order-entry codes** carried by the inbound views ([OeNewOrderView],
/// [OeCancelReplaceView]) for enumerated fields, and by [OeCancelRejectView] for the cancel
/// reject reason (F-040 / ADR-036, Rule DEC-2).
///
/// The platform validates and maps these codes; it never sees a dialect's wire values. A plugin
/// maps its dialect's wire values to them on decode. The codes are numerically the FIX 4.4 /
/// 5.0 values, so those dialects map by identity; a dialect whose wire values differ (or that
/// lacks a value) translates, and passes an unknown wire value through unchanged so the
/// platform rejects it.
public final class OeCodes {

    /// Side: buy.
    public static final int SIDE_BUY = 1;
    /// Side: sell.
    public static final int SIDE_SELL = 2;
    /// Side: sell short.
    public static final int SIDE_SELL_SHORT = 5;
    /// Side: sell short exempt.
    public static final int SIDE_SELL_SHORT_EXEMPT = 6;

    /// Order type: market.
    public static final int ORD_TYPE_MARKET = 1;
    /// Order type: limit.
    public static final int ORD_TYPE_LIMIT = 2;
    /// Order type: stop.
    public static final int ORD_TYPE_STOP = 3;
    /// Order type: stop limit.
    public static final int ORD_TYPE_STOP_LIMIT = 4;
    /// Order type: market on open (the legacy single-value form; the code is the letter `M`).
    public static final int ORD_TYPE_MARKET_ON_OPEN = 'M';
    /// Order type: market on close (the legacy single-value form; the code is the letter `C`).
    public static final int ORD_TYPE_MARKET_ON_CLOSE = 'C';
    /// Order type: pegged (the code is the letter `P`).
    public static final int ORD_TYPE_PEGGED = 'P';

    /// Time in force: day.
    public static final int TIF_DAY = 0;
    /// Time in force: good till cancel.
    public static final int TIF_GTC = 1;
    /// Time in force: at the opening.
    public static final int TIF_OPG = 2;
    /// Time in force: immediate or cancel.
    public static final int TIF_IOC = 3;
    /// Time in force: fill or kill.
    public static final int TIF_FOK = 4;
    /// Time in force: at the close.
    public static final int TIF_CLO = 5;
    /// Time in force: good till date.
    public static final int TIF_GTD = 6;

    /// Peg price type: mid-price peg.
    public static final int PEG_MIDPOINT = 2;
    /// Peg price type: last peg.
    public static final int PEG_LAST = 3;
    /// Peg price type: market peg.
    public static final int PEG_MARKET = 4;
    /// Peg price type: primary peg.
    public static final int PEG_PRIMARY = 5;

    /// Handling instruction: automated execution, private (the only value the venue accepts).
    public static final int HANDL_INST_AUTOMATED_PRIVATE = 1;

    /// Cancel reject reason: too late to cancel (the order is already filled or otherwise done).
    public static final int CXL_REJ_TOO_LATE = 0;
    /// Cancel reject reason: unknown order.
    public static final int CXL_REJ_UNKNOWN_ORDER = 1;
    /// Cancel reject reason: the order is already pending cancel or pending replace.
    public static final int CXL_REJ_ALREADY_PENDING = 3;
    /// Cancel reject reason: duplicate `ClOrdID` on the request.
    public static final int CXL_REJ_DUPLICATE_CL_ORD_ID = 6;
    /// Cancel reject reason: other (the text carries the cause).
    public static final int CXL_REJ_OTHER = 99;

    private OeCodes() { }
}
