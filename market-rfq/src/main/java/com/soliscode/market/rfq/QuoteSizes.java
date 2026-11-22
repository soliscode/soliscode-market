/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

/// T-0358 (Feature 011 design "Partial sizes", Rule TE-4): the size rules of a quote and of an
/// acceptance, apart from [RfqProcessor], which applies them.
///
/// - **A side's size** is the size stated on it: its own BidSize or OfferSize, else the quote's
///   OrderQty; a size is stated when it is above 0. A side with none stated is for the requested size.
/// - **The tradeable size** on a side follows the quantity policy: `EXACT` the requested size,
///   `DEALER_QUANTITY` the side's size, `MINIMUM` the smaller of the two.
/// - **The quote's floor** is the instrument's minimum, or with the size shown the smaller of the
///   minimum and the requested size; it applies to stated sizes only, so a quote for the whole size
///   asked is always taken and nothing tells a dealer a hidden size.
/// - **The acceptance's floor** is the smaller of the minimum and the tradeable size, so the whole of
///   a quote can always be taken.
///
/// A refusal's text is built only when something is refused; nothing allocates otherwise (N-10).
final class QuoteSizes {

    /// `market.rfq.quantity-matching`: the requested size must be quoted, and trades.
    static final int EXACT = 0;
    /// The quote's size trades.
    static final int DEALER_QUANTITY = 1;
    /// The smaller of the quote's size and the requested size trades.
    static final int MINIMUM = 2;

    /// Refusal of a size sent at 0 or less, or of a size other than the request's under `EXACT`.
    static final String NOT_ABOVE_ZERO = "Quoted quantity must be above 0";
    static final String NOT_REQUESTED = "Quoted quantity must match requested quantity";

    private QuoteSizes() {
    }

    /// The size stated on a side: its own size, else the quote's OrderQty; 0 when neither is.
    ///
    /// @param own the side's own BidSize or OfferSize, 0 when not sent
    /// @param orderQty the quote's OrderQty, 0 when not sent
    /// @return the stated size, or 0
    static long stated(final long own, final long orderQty) {
        if (own > 0) {
            return own;
        }
        return orderQty > 0 ? orderQty : 0L;
    }

    /// The size a side is taken for: its stated size, else the requested size.
    ///
    /// @param stated the side's stated size, or 0
    /// @param requested the request's size
    /// @return the size taken
    static long taken(final long stated, final long requested) {
        return stated > 0 ? stated : requested;
    }

    /// The size a side trades under the policy.
    ///
    /// @param policy [#EXACT], [#DEALER_QUANTITY] or [#MINIMUM]
    /// @param taken the size the side is taken for
    /// @param requested the request's size
    /// @return the tradeable size
    static long tradeable(final int policy, final long taken, final long requested) {
        return switch (policy) {
            case DEALER_QUANTITY -> taken;
            case MINIMUM -> Math.min(taken, requested);
            default -> requested;
        };
    }

    /// The quote's floor: the minimum, or with the size shown the smaller of it and the requested size.
    ///
    /// @param minimum the instrument's minimum, 0 for none
    /// @param requested the request's size
    /// @param sizeShown whether the RFQ tells dealers the size
    /// @return the floor, 0 for none
    static long quoteFloor(final long minimum, final long requested, final boolean sizeShown) {
        return sizeShown ? Math.min(minimum, requested) : minimum;
    }

    /// Why a quote's sizes are refused, or null: a size sent at 0 or less (the session layer passes a 0
    /// sent as -1) in OrderQty or on a side the requester may take (a buy's offer, a sell's bid, both on a
    /// two-way request), then each such side on its own size: the requested size under `EXACT`, else a
    /// stated size at least the quote's floor. A side the requester cannot take is not checked.
    ///
    /// @param policy the quantity policy
    /// @param requestSide the request's side: 0 buy, 1 sell, 2 two-way
    /// @param requested the request's size
    /// @param floor the quote's floor ([#quoteFloor]), 0 for none
    /// @param orderQty the quote's OrderQty, 0 when not sent
    /// @param bidSent its BidSize, 0 when not sent
    /// @param offerSent its OfferSize, 0 when not sent
    /// @return the refusal's text, or null
    static @Nullable String quoteRefusal(final int policy, final int requestSide, final long requested,
                                         final long floor, final long orderQty, final long bidSent,
                                         final long offerSent) {
        if (orderQty < 0 || (requestSide != 0 && bidSent < 0) || (requestSide != 1 && offerSent < 0)) {
            return NOT_ABOVE_ZERO;
        }
        String problem = null;
        if (requestSide != 0) {
            problem = sideRefusal(policy, requested, floor, stated(bidSent, orderQty), bidSent > 0, true);
        }
        if (problem == null && requestSide != 1) {
            problem = sideRefusal(policy, requested, floor, stated(offerSent, orderQty), offerSent > 0, false);
        }
        return problem;
    }

    /// Why a side of a quote the requester may take is refused, or null when it is not.
    ///
    /// @param policy the quantity policy
    /// @param requested the request's size
    /// @param floor the quote's floor ([#quoteFloor]), 0 for none
    /// @param stated the side's stated size, or 0
    /// @param ownSent whether the side's own BidSize or OfferSize is the size stated (else OrderQty)
    /// @param bid whether the side is the bid
    /// @return the refusal's text, or null
    static @Nullable String sideRefusal(final int policy, final long requested, final long floor,
                                        final long stated, final boolean ownSent, final boolean bid) {
        if (policy == EXACT) {
            return taken(stated, requested) == requested ? null : NOT_REQUESTED;
        }
        if (stated > 0 && stated < floor) {
            String field = !ownSent ? "OrderQty" : bid ? "BidSize" : "OfferSize";
            return "Quoted " + field + " " + stated + " is below the minimum, " + floor;
        }
        return null;
    }

    /// Why an acceptance's or a counter's OrderQty is refused, or null when it is not: it must be at
    /// least the smaller of the minimum and the tradeable size, and at most the tradeable size.
    ///
    /// @param quantity the OrderQty sent, 0 when absent (the tradeable size)
    /// @param tradeable the quote's tradeable size on the side taken
    /// @param minimum the instrument's minimum, 0 for none
    /// @return the refusal's text, or null
    static @Nullable String acceptanceRefusal(final long quantity, final long tradeable, final long minimum) {
        if (quantity <= 0) {
            return null;
        }
        if (quantity > tradeable) {
            return "OrderQty (38) is above the quote's size, " + tradeable;
        }
        long floor = Math.min(minimum, tradeable);
        if (quantity < floor) {
            return "OrderQty (38) is below the minimum, " + floor;
        }
        return null;
    }

    /// The size an acceptance or a counter trades: its OrderQty, else the tradeable size.
    ///
    /// @param quantity the OrderQty sent, 0 when absent
    /// @param tradeable the quote's tradeable size on the side taken
    /// @return the size to trade
    static long toTrade(final long quantity, final long tradeable) {
        return quantity > 0 ? quantity : tradeable;
    }
}
