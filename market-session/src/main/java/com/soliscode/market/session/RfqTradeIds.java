/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;

/// T-0307, T-0617 (ADR 067, section 9): the ids an RFQ trade's two sides know it by, from the context records
/// taken into an [RfqIds] (ADR 065, section 4): each leg's OrderID and ClOrdID, as its ExecutionReport states them,
/// and each side's CompID. The gateway's response poller and the drop-copy role's reader of RFQ's output build an
/// [RfqTradeListener.RfqTrade] with them, so that both name a trade's sides alike.
///
/// Thread safety: stateless; as safe as the [RfqIds] it reads.
public final class RfqTradeIds {

    private RfqTradeIds() {
    }

    /// A trade from its two legs, with each side's ids.
    ///
    /// @param ids the ids taken in from the context records
    /// @param requesterLeg the requester's leg (written first)
    /// @param dealerLeg the dealer's leg
    /// @return the trade
    public static RfqTradeListener.RfqTrade trade(final RfqIds ids, final RfqEvent requesterLeg,
            final RfqEvent dealerLeg) {
        return new RfqTradeListener.RfqTrade(requesterLeg, dealerLeg,
                orderIdOf(requesterLeg, true), clOrdIdOf(ids, requesterLeg, true),
                orderIdOf(dealerLeg, false), clOrdIdOf(ids, dealerLeg, false),
                compIdOf(ids, requesterLeg), compIdOf(ids, dealerLeg));
    }

    /// A leg's OrderID, as its ExecutionReport states it.
    ///
    /// @param leg the leg
    /// @param requester whether it is the requester's
    /// @return the venue's RFQ id and `-1` for the requester, `-2` for the dealer
    public static String orderIdOf(final RfqEvent leg, final boolean requester) {
        return RfqIds.venueRfqId(leg.rfqId()) + (requester ? "-1" : "-2");
    }

    /// A leg's ClOrdID, as its ExecutionReport states it: the requester's QuoteRespID (or, under AUTO_BEST, its
    /// QuoteReqID), the dealer's own QuoteID.
    ///
    /// @param ids the ids taken in
    /// @param leg the leg
    /// @param requester whether it is the requester's
    /// @return the ClOrdID, or `null` when not known
    public static @Nullable String clOrdIdOf(final RfqIds ids, final RfqEvent leg, final boolean requester) {
        if (requester) {
            String hit = ids.response(leg.requestRef());
            if (hit != null) {
                return hit;
            }
            RfqIds.Rfq rfq = ids.rfq(leg.rfqId());
            return rfq != null ? rfq.quoteReqId() : null;
        }
        return quoteIdFor(ids, leg);
    }

    /// The QuoteID the target of an event knows its quote by: for the requester the venue's QuoteID (`Q` and
    /// digits), for the dealer its own.
    ///
    /// @param ids the ids taken in
    /// @param event the event
    /// @return the QuoteID, or `null` when the event names no quote
    public static @Nullable String quoteIdFor(final RfqIds ids, final RfqEvent event) {
        if (event.quoteId() <= 0) {
            // ADR 065: a quote the engine refused before giving it an id (its QuoteID used again).
            return ids.refusedClientId(event.participantId(), RfqEvent.CLIENT_ID_QUOTE_ID);
        }
        RfqIds.Rfq rfq = ids.rfq(event.rfqId());
        if (rfq != null && rfq.isRequester(event.participantId())) {
            return RfqIds.venueQuoteId(event.quoteId());
        }
        RfqIds.Quote quote = ids.quote(event.quoteId());
        return quote != null ? quote.dealerQuoteId() : RfqIds.venueQuoteId(event.quoteId());
    }

    /// The CompID of the participant an event is for.
    ///
    /// @param ids the ids taken in
    /// @param event the event
    /// @return the CompID, or `null` when not known
    public static @Nullable String compIdOf(final RfqIds ids, final RfqEvent event) {
        String compId = ids.compIdOf(event.participantId());
        return compId == null || compId.isEmpty() ? null : compId;
    }
}
