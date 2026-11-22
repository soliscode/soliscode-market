/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.session.artiogen.builder.QuoteStatusReportEncoder;

/// The QuoteStatusReports (35=AI) the session layer sends alone: a refused Quote or QuoteCancel,
/// and a QuoteStatusRequest it can answer without the engine (T-0288, T-0303).
///
/// T-0351: FIX 4.4 requires QuoteID (117) and the Instrument on every QuoteStatusReport, so both
/// are always written: the id and the Symbol the message gave, else [RfqIds#NO_RFQ_ID] and
/// [RfqIds#NO_SYMBOL]. Off the hot path: a fresh encoder per refusal.
final class RfqStatusRefusals {

    /// QuoteStatus 9, Quote Not Found.
    static final int QUOTE_NOT_FOUND = 9;
    /// T-0363: QuoteStatus 5, Rejected.
    static final int REJECTED = 5;

    private RfqStatusRefusals() { }

    /// A refused Quote or QuoteCancel: QuoteReqID and QuoteID echoed, FIX 4.4's QuoteStatusReport
    /// having no QuoteRejectReason (300), so the reason is in Text.
    ///
    /// @param quoteReqId the message's QuoteReqID
    /// @param quoteId the message's QuoteID, or `null`
    /// @param symbol the message's Symbol, or `null`
    /// @param quoteStatus the QuoteStatus (5 Rejected, 9 Quote Not Found)
    /// @param reason the reason
    /// @return the report
    static QuoteStatusReportEncoder quoteRefused(final String quoteReqId, final @Nullable String quoteId,
            final @Nullable String symbol, final int quoteStatus, final String reason) {
        QuoteStatusReportEncoder enc = report(quoteId, symbol, quoteStatus, reason);
        enc.quoteReqID(quoteReqId);
        return enc;
    }

    /// A QuoteStatusRequest answered with QuoteStatus 9, its QuoteStatusReqID echoed.
    ///
    /// @param quoteStatusReqId the request's QuoteStatusReqID
    /// @param quoteId the QuoteID the request named, or `null`
    /// @param symbol the Symbol the request named, or `null`
    /// @param reason the reason
    /// @return the report
    static QuoteStatusReportEncoder statusNotFound(final String quoteStatusReqId, final @Nullable String quoteId,
            final @Nullable String symbol, final String reason) {
        return statusRefused(quoteStatusReqId, quoteId, symbol, QUOTE_NOT_FOUND, reason);
    }

    /// T-0363: a QuoteStatusRequest answered with the QuoteStatus given (5 Rejected, 9 Quote Not
    /// Found), its QuoteStatusReqID echoed.
    ///
    /// @param quoteStatusReqId the request's QuoteStatusReqID
    /// @param quoteId the QuoteID the request named, or `null`
    /// @param symbol the Symbol the request named, or `null`
    /// @param quoteStatus the QuoteStatus (297)
    /// @param reason the reason
    /// @return the report
    static QuoteStatusReportEncoder statusRefused(final String quoteStatusReqId, final @Nullable String quoteId,
            final @Nullable String symbol, final int quoteStatus, final String reason) {
        QuoteStatusReportEncoder enc = report(quoteId, symbol, quoteStatus, reason);
        enc.quoteStatusReqID(quoteStatusReqId);
        return enc;
    }

    private static QuoteStatusReportEncoder report(final @Nullable String quoteId, final @Nullable String symbol,
            final int quoteStatus, final String reason) {
        QuoteStatusReportEncoder enc = new QuoteStatusReportEncoder();
        enc.quoteID(quoteId != null && !quoteId.isEmpty() ? quoteId : RfqIds.NO_RFQ_ID);
        enc.instrument().symbol(symbol != null && !symbol.isEmpty() ? symbol : RfqIds.NO_SYMBOL);
        enc.quoteStatus(quoteStatus);
        enc.text(reason);
        return enc;
    }
}
