/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.fixoe.spi.OeMassCancelRequestType;
import com.soliscode.market.api.fixoe.spi.OeMassCancelSide;
import com.soliscode.market.api.fixoe.spi.OeRequestProblem;
import com.soliscode.market.session.fixoe.plugins.MassCancelDecoder;

/// A mass cancel as the platform reads it, whichever protocol it came on (Feature 040 §6.3).
///
/// @param clOrdId           the request's ClOrdID, empty when it is not known
/// @param type              its type
/// @param side              its side
/// @param instrument        what it names
/// @param symbol            the known instrument's symbol, or an unknown one's when it was sent
/// @param instrumentId      the known instrument's id
/// @param instrumentRefusal why the instrument cannot be used, or empty
/// @param problem           what the dialect finds wrong, or `null`
/// @param failed            whether the request could not be read, so that nothing else is to be used
///                          but its ClOrdID and its type
public record MassCancelRequestDescriptor(
        String clOrdId,
        OeMassCancelRequestType type,
        OeMassCancelSide side,
        MassCancelInstrument instrument,
        @Nullable String symbol,
        @Nullable Integer instrumentId,
        String instrumentRefusal,
        @Nullable OeRequestProblem problem,
        boolean failed) {

    /// Returns the ClOrdID that a mass cancel's answer has, whichever dialect or scan read it.
    ///
    /// @param read the ClOrdID that was read, or `null` when the scan found none; a view that gives
    ///             `null` has failed, which its caller checks first
    /// @return it, or its first [MassCancelDecoder#MAX_CL_ORD_ID] characters; empty when there is none
    static String answerClOrdId(final @Nullable CharSequence read) {
        if (read == null) {
            return "";
        }
        return read.length() <= MassCancelDecoder.MAX_CL_ORD_ID ? read.toString()
                : read.subSequence(0, MassCancelDecoder.MAX_CL_ORD_ID).toString();
    }

    /// Returns a request that names no instrument.
    ///
    /// @param clOrdId its ClOrdID
    /// @param type its type
    /// @param side its side
    /// @param problem what the dialect finds wrong, or `null`
    /// @return the request
    static MassCancelRequestDescriptor unnamed(final String clOrdId, final OeMassCancelRequestType type,
            final OeMassCancelSide side, final @Nullable OeRequestProblem problem) {
        return new MassCancelRequestDescriptor(clOrdId, type, side, MassCancelInstrument.NONE, null, null, "",
                problem, false);
    }

    /// Returns this request as one that failed after it was read. Its type is kept for the answer,
    /// unless its problem is that no report can have the type, such as one that is repeated.
    ///
    /// @return the failed request
    MassCancelRequestDescriptor asFailed() {
        OeRequestProblem found = problem;
        return failed(clOrdId, found != null && RequestProblems.noReport(found) ? OeMassCancelRequestType.MISSING
                : type);
    }

    /// Returns a request that could not be read.
    ///
    /// @param clOrdId its ClOrdID, empty when it is not known
    /// @param type its type, missing when it was not read
    /// @return the request
    static MassCancelRequestDescriptor failed(final String clOrdId, final OeMassCancelRequestType type) {
        return new MassCancelRequestDescriptor(clOrdId, type, OeMassCancelSide.INVALID, MassCancelInstrument.NONE,
                null, null, "", null, true);
    }
}
