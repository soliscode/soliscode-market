/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api.fixoe.spi;

/// The **canonical order-entry codes** that are numbers: the peg price type and handling instruction
/// of the inbound views ([OeNewOrderView], [OeCancelReplaceView]), and [OeCancelRejectView]'s cancel
/// reject reason (F-040 / ADR-036, Rule DEC-2). The side, order type, time in force and execution
/// instructions have types of their own: [OeSide], [OeOrdType], [OeTimeInForce] and [OeExecInst].
///
/// The platform validates and maps these codes; it never sees a dialect's wire values. A plugin
/// maps its dialect's wire values to them on decode, and passes an unknown one through so the
/// platform rejects it.
public final class OeCodes {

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
