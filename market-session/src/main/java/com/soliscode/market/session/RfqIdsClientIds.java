/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqClientIds;

/// T-0309 (RQ-9): the ids clients know an RFQ, its dealers and its quotes by, from the session layer's
/// [RfqIds], for audit's best-execution records.
///
/// Thread safety: read from the audit thread; [RfqIds#rfq], [RfqIds#quote] and [RfqIds#compIdOf]
/// read concurrent maps (and the participant allocator, which is synchronized).
public final class RfqIdsClientIds implements RfqClientIds {

    private final RfqIds ids;

    /// Creates the adapter.
    ///
    /// @param idsArg the session layer's RFQ ids
    public RfqIdsClientIds(final RfqIds idsArg) {
        this.ids = idsArg;
    }

    @Override
    public @Nullable String requesterCompId(final long rfqId) {
        RfqIds.Rfq rfq = ids.rfq(rfqId);
        return rfq != null ? rfq.requesterCompId() : null;
    }

    @Override
    public @Nullable String quoteReqId(final long rfqId) {
        RfqIds.Rfq rfq = ids.rfq(rfqId);
        return rfq != null ? rfq.quoteReqId() : null;
    }

    @Override
    public @Nullable String compIdOf(final int participantId) {
        return ids.compIdOf(participantId);
    }

    @Override
    public @Nullable String dealerCompIdOfQuote(final long quoteId) {
        RfqIds.Quote quote = ids.quote(quoteId);
        return quote != null ? quote.dealer() : null;
    }

    @Override
    public @Nullable String dealerQuoteId(final long quoteId) {
        RfqIds.Quote quote = ids.quote(quoteId);
        return quote != null ? quote.dealerQuoteId() : null;
    }
}
