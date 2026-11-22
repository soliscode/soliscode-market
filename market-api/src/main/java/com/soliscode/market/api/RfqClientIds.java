/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import org.jspecify.annotations.Nullable;

/// T-0309 (RQ-9): the ids clients know an RFQ, its dealers and its quotes by, which the session layer
/// keeps and the RFQ engine never sees; audit adds them to each best-execution record
/// ([RfqBestExecution#withClientIds]). Each answer is `null` once the session layer no longer
/// remembers the RFQ or quote, or where no session layer runs.
///
/// Thread safety: implementations are read from the audit thread while the session layer writes.
public interface RfqClientIds {

    /// No session layer: every id `null`.
    RfqClientIds NONE = new RfqClientIds() {
    };

    /// The RFQ id clients see.
    ///
    /// @param rfqId the venue's RFQ id
    /// @return `R<n>`
    static String venueRfqId(final long rfqId) {
        return "R" + rfqId;
    }

    /// The quote id clients see.
    ///
    /// @param quoteId the venue's quote id
    /// @return `Q<n>`
    static String venueQuoteId(final long quoteId) {
        return "Q" + quoteId;
    }

    /// The requester's CompID.
    ///
    /// @param rfqId the venue's RFQ id
    /// @return the CompID, or `null`
    default @Nullable String requesterCompId(final long rfqId) {
        return null;
    }

    /// The requester's QuoteReqID.
    ///
    /// @param rfqId the venue's RFQ id
    /// @return the QuoteReqID, or `null`
    default @Nullable String quoteReqId(final long rfqId) {
        return null;
    }

    /// A participant's CompID (ADR 048).
    ///
    /// @param participantId the participant id
    /// @return the CompID, or `null`
    default @Nullable String compIdOf(final int participantId) {
        return null;
    }

    /// The CompID of the dealer that sent a quote.
    ///
    /// @param quoteId the venue's quote id
    /// @return the CompID, or `null`
    default @Nullable String dealerCompIdOfQuote(final long quoteId) {
        return null;
    }

    /// The dealer's own QuoteID for a quote.
    ///
    /// @param quoteId the venue's quote id
    /// @return the QuoteID, or `null`
    default @Nullable String dealerQuoteId(final long quoteId) {
        return null;
    }
}
