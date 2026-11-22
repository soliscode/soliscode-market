/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqEvent;

/// T-0307 (Feature 011 RQ-7, ADR 049): told by the RFQ response poller of what RFQ trades the
/// downstream consumers need, in the RFQ event journal's order, on the poller's thread.
///
/// A restart re-reads the events after the poller's reported position, so a listener may be told of
/// an event again (one read but not yet reported before the stop), as order-book consumers may.
public interface RfqTradeListener {

    /// Each `TRADE_EXECUTED` leg and each `EOD_CUT`, as read, before it is routed.
    ///
    /// @param event the event
    /// @param position its position in the RFQ event journal
    default void onJournaled(final RfqEvent event, final long position) {
        // nothing
    }

    /// A trade, once both its legs are read.
    ///
    /// @param trade the trade
    default void onTrade(final RfqTrade trade) {
        // nothing
    }

    /// A trade's two legs, with each side's ids as its ExecutionReport states them.
    ///
    /// @param requesterLeg the requester's leg (written first)
    /// @param dealerLeg the dealer's leg
    /// @param requesterOrderId the requester's OrderID (37)
    /// @param requesterClOrdId the requester's ClOrdID (11), or `null`
    /// @param dealerOrderId the dealer's OrderID
    /// @param dealerClOrdId the dealer's ClOrdID (its own QuoteID), or `null`
    /// @param requesterCompId the requester's CompID, or `null` when not known
    /// @param dealerCompId the dealer's CompID, or `null` when not known
    record RfqTrade(RfqEvent requesterLeg, RfqEvent dealerLeg, String requesterOrderId,
                    @Nullable String requesterClOrdId, String dealerOrderId, @Nullable String dealerClOrdId,
                    @Nullable String requesterCompId, @Nullable String dealerCompId) {
    }
}
