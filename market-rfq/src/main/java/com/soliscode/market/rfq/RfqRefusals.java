/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqSessionState;

/// The checks [RfqProcessor] makes of a quote, a hit and a counter before it looks further, each
/// giving the refusal's text or `null` when the check passes. They read only what they are given and
/// build no text but constants, so nothing allocates (N-10).
final class RfqRefusals {

    private RfqRefusals() {
    }

    /// The refusal of a quote's QuoteType.
    ///
    /// @param quoteType the quote's QuoteType, or below 0 when it had none
    /// @param answer whether the quote is the countered dealer's re-quote
    /// @param requestedQuoteType what the request asked for: 1 tradeable quotes only, 0 indicative too
    /// @return the refusal, or `null`
    static @Nullable String quoteType(final int quoteType, final boolean answer, final int requestedQuoteType) {
        if (quoteType < 0) {
            return "QuoteType required";
        }
        // T-0357: QuoteType 3 (Counter) is FIX 4.4's for a quote answering a counter, and only that; a
        // counter is answered by a firm quote.
        if (quoteType == RfqProcessor.QUOTE_TYPE_COUNTER && !answer) {
            return RfqProcessor.COUNTER_TYPE_REFUSED;
        }
        if (answer && quoteType == 0) {
            return RfqProcessor.INDICATIVE_ANSWER_REFUSED;
        }
        // T-0342: a request for tradeable quotes takes no indicative one.
        if (quoteType == 0 && requestedQuoteType != 0) {
            return RfqProcessor.INDICATIVE_REFUSED;
        }
        return null;
    }

    /// The refusal of a quote's sizes or prices.
    ///
    /// @param command the Quote command
    /// @param policy the quantity matching policy ([QuoteSizes#EXACT] and the others)
    /// @param showSize whether the dealers were told the size
    /// @param side the request's side
    /// @param requested the requested size
    /// @param minQuoteSize the instrument's minimum quote size
    /// @return the refusal, or `null`
    static @Nullable String quoteTerms(final RfqCommand command, final int policy, final boolean showSize,
                                       final int side, final long requested, final long minQuoteSize) {
        // T-0312 (Rule TE-4 under hidden size): a dealer not told the size states none under EXACT; any
        // size stated is refused alike, so no size can be found by trying.
        long orderQty = command.quantity();
        long bidSent = command.bidQuantity();
        long offerSent = command.askQuantity();
        if (!showSize && policy == QuoteSizes.EXACT && (orderQty > 0 || bidSent > 0 || offerSent > 0)) {
            return RfqProcessor.SIZE_NOT_SHOWN;
        }
        String sizeProblem = QuoteSizes.quoteRefusal(policy, side, requested,
            QuoteSizes.quoteFloor(minQuoteSize, requested, showSize), orderQty, bidSent, offerSent);
        if (sizeProblem != null) {
            return sizeProblem;
        }
        // T-0302: the side the requester can trade on must be quoted, at a price above 0.
        return sidePrices(side, command.bidPrice(), command.askPrice());
    }

    /// T-0302: the refusal of a quote without a price above 0 on the side the requester can trade on
    /// (both sides on a two-way request).
    ///
    /// @param side the request's side: 0 buy, 1 sell, 2 two-way
    /// @param bid the quote's bid price
    /// @param offer the quote's offer price
    /// @return the refusal, or `null`
    static @Nullable String sidePrices(final int side, final long bid, final long offer) {
        if (side != 1 && offer <= 0) {
            return side == 0 ? "OfferPx is required: the requester buys" : "Both BidPx and OfferPx are required";
        }
        if (side != 0 && bid <= 0) {
            return side == 1 ? "BidPx is required: the requester sells" : "Both BidPx and OfferPx are required";
        }
        return null;
    }

    /// The refusal of a hit for the RFQ's mode, state or the side the hit named.
    ///
    /// @param autoBest whether the venue executes against the best quote itself
    /// @param tradeSide the side the requester takes, or below 0 when a two-way hit named none
    /// @param state the RFQ's state
    /// @param sealed whether the requester is shown quotes only when quoting closes
    /// @return the refusal, or `null`
    static @Nullable String acceptance(final boolean autoBest, final int tradeSide,
                                       final @Nullable RfqSessionState state, final boolean sealed) {
        if (autoBest) {
            return "The venue executes against the best quote (AUTO_BEST)";
        }
        if (tradeSide < 0) {
            return RfqProcessor.SIDE_REQUIRED;
        }
        boolean liveAcceptance = state == RfqSessionState.OPEN && !sealed;
        if (state != RfqSessionState.QUOTES_PRESENTED && state != RfqSessionState.NEGOTIATING && !liveAcceptance) {
            return state == RfqSessionState.OPEN ? "Quotes are shown when quoting closes"
                : "RFQ not in executable state";
        }
        return null;
    }

    /// The refusal of a counter for the RFQ's mode or state.
    ///
    /// @param allowNegotiation whether negotiation is enabled
    /// @param autoBest whether the venue executes against the best quote itself
    /// @param state the RFQ's state
    /// @param sealed whether the requester is shown quotes only when quoting closes
    /// @return the refusal, or `null`
    static @Nullable String counter(final boolean allowNegotiation, final boolean autoBest,
                                    final @Nullable RfqSessionState state, final boolean sealed) {
        if (!allowNegotiation || autoBest) {
            return "Negotiation not enabled";
        }
        if (state == RfqSessionState.NEGOTIATING) {
            return "Counter already outstanding";
        }
        boolean shown = state == RfqSessionState.QUOTES_PRESENTED || (state == RfqSessionState.OPEN && !sealed);
        if (!shown) {
            return state == RfqSessionState.OPEN ? "Quotes are shown when quoting closes"
                : "RFQ not in presentable state";
        }
        return null;
    }

    /// Whether a quote's ValidUntilTime has passed.
    ///
    /// @param quote the quote
    /// @param nowMs the venue's time (epoch ms), or 0 not to check
    /// @return `true` when it has a ValidUntilTime at or before `nowMs`
    static boolean expiredAt(final QuoteEntry quote, final long nowMs) {
        return nowMs > 0 && quote.validUntilTime() > 0 && nowMs >= quote.validUntilTime();
    }
}
