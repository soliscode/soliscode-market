/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.Side;

/// Mutable value holder for a single dealer's quote within an RFQ session.
/// Implements the `Quote` interface from market-api for use with
/// strategy interfaces.
///
/// Pre-allocated and reset between RFQ sessions -- no per-quote heap
/// allocation.
///
/// Thread safety: NOT thread-safe. Single-threaded access from RfqProcessor.
public class QuoteEntry implements Quote {

    private int dealerSessionId;
    private long quoteId;
    private long bidPrice;
    private long askPrice;
    private long quantity;
    private int quoteType;       // 0=Indicative, 1=Tradeable
    private long validUntilTime; // epoch ms, 0 = no expiry
    // State values: 0=ACTIVE_INDICATIVE, 1=ACTIVE_TRADEABLE, 2=PASSED, 3=WITHDRAWN, 4=QUOTE_EXPIRED
    private int state;
    /// T-0307: the dealer's account, from its Quote's Account (1); 0 when none.
    private int accountId;
    /// T-0358 (design "Partial sizes"): the size the dealer stated on each side (the side's own BidSize
    /// or OfferSize, else OrderQty), 0 where it stated none.
    private long statedBidQuantity;
    private long statedOfferQuantity;
    /// T-0358: the size each side is taken for: its stated size, else the requested size.
    private long bidQuantity;
    private long offerQuantity;

    /// Creates an uninitialized entry. Call `set` before use.
    public QuoteEntry() {
        // all fields default to zero
    }

    // Quote interface accessors
    @Override public long quoteId()        { return quoteId; }
    @Override public int dealerSessionId() { return dealerSessionId; }
    @Override public long bidPrice()       { return bidPrice; }
    @Override public long askPrice()       { return askPrice; }
    @Override public long quantity()       { return quantity; }

    /// T-0358: the size on the side a requester taking `side` trades against: the offer's for a buy, the
    /// bid's for a sell.
    @Override
    public long quantity(final Side side) {
        return side == Side.BUY ? offerQuantity : bidQuantity;
    }
    @Override public int quoteType()       { return quoteType; }
    @Override public long validUntilEpochMs() {
        return (validUntilTime == 0) ? Long.MAX_VALUE : validUntilTime;
    }

    /// T-0303: the quote's own expiry as the dealer sent it (epoch ms); 0 when it has none.
    ///
    /// @return the expiry, or 0
    public long validUntilTime() {
        return validUntilTime;
    }

    /// Returns whether this entry is in an active state (indicative or tradeable).
    ///
    /// @return `true` if active
    public boolean isActive() {
        return state == 0 || state == 1;
    }

    /// Returns whether this entry is tradeable (executable).
    ///
    /// @return `true` if tradeable
    public boolean isTradeable() {
        return state == 1;
    }

    /// Sets all fields for a new quote from a dealer.
    ///
    /// @param dealerSessionIdArg the dealer's session identifier
    /// @param quoteIdArg the quote identifier
    /// @param bidPriceArg bid price (fixed-point)
    /// @param askPriceArg ask price (fixed-point)
    /// @param quantityArg quoted quantity
    /// @param quoteTypeArg 0 for indicative, 1 for tradeable
    /// @param validUntilTimeArg expiry epoch ms (0 = no expiry)
    public void set(final int dealerSessionIdArg, final long quoteIdArg, final long bidPriceArg,
                    final long askPriceArg, final long quantityArg, final int quoteTypeArg,
                    final long validUntilTimeArg) {
        this.dealerSessionId = dealerSessionIdArg;
        this.quoteId = quoteIdArg;
        this.bidPrice = bidPriceArg;
        this.askPrice = askPriceArg;
        this.quantity = quantityArg;
        this.quoteType = quoteTypeArg;
        this.validUntilTime = validUntilTimeArg;
        this.state = (quoteTypeArg == 0) ? 0 : 1;
        this.bidQuantity = quantityArg;
        this.offerQuantity = quantityArg;
        this.statedBidQuantity = 0L;
        this.statedOfferQuantity = 0L;
    }

    /// Updates an existing quote, preserving the dealer session ID.
    ///
    /// @param quoteIdArg the new quote identifier
    /// @param bidPriceArg new bid price (fixed-point)
    /// @param askPriceArg new ask price (fixed-point)
    /// @param quantityArg new quoted quantity
    /// @param quoteTypeArg 0 for indicative, 1 for tradeable
    /// @param validUntilTimeArg new expiry epoch ms (0 = no expiry)
    public void update(final long quoteIdArg, final long bidPriceArg, final long askPriceArg,
                       final long quantityArg, final int quoteTypeArg, final long validUntilTimeArg) {
        set(this.dealerSessionId, quoteIdArg, bidPriceArg, askPriceArg, quantityArg,
            quoteTypeArg, validUntilTimeArg);
    }

    /// T-0307 (ADR 049): the dealer's account, the venue's id for the Account (1) on its Quote.
    ///
    /// @return the account id, or 0
    public int accountId() {
        return accountId;
    }

    /// T-0307 (ADR 049): sets the dealer's account, from the Quote that set or revised this entry.
    ///
    /// @param accountIdArg the account id, or 0
    public void accountId(final int accountIdArg) {
        this.accountId = accountIdArg;
    }

    /// T-0358 (T-0312's rule, per side): the size the dealer stated at its bid, restated to it on its
    /// status answers and shown to the requester as sent; 0 when it stated none.
    ///
    /// @return the stated bid size, or 0
    public long statedBidQuantity() {
        return statedBidQuantity;
    }

    /// T-0358: the size the dealer stated at its offer; 0 when it stated none.
    ///
    /// @return the stated offer size, or 0
    public long statedOfferQuantity() {
        return statedOfferQuantity;
    }

    /// T-0358: sets each side's sizes, from the Quote that set or revised this entry.
    ///
    /// @param bidQuantityArg the size the bid is taken for
    /// @param offerQuantityArg the size the offer is taken for
    /// @param statedBidArg the size stated at the bid, or 0
    /// @param statedOfferArg the size stated at the offer, or 0
    public void sizes(final long bidQuantityArg, final long offerQuantityArg, final long statedBidArg,
                      final long statedOfferArg) {
        this.bidQuantity = bidQuantityArg;
        this.offerQuantity = offerQuantityArg;
        this.statedBidQuantity = statedBidArg;
        this.statedOfferQuantity = statedOfferArg;
    }

    /// Transitions this entry to PASSED state.
    public void markPassed()    { this.state = 2; }

    /// Transitions this entry to WITHDRAWN state.
    public void markWithdrawn() { this.state = 3; }

    /// Transitions this entry to QUOTE_EXPIRED state.
    public void markExpired()   { this.state = 4; }

    /// Resets all fields to zero for reuse in a new RFQ session.
    public void reset() {
        this.dealerSessionId = 0;
        this.quoteId = 0;
        this.bidPrice = 0;
        this.askPrice = 0;
        this.quantity = 0;
        this.quoteType = 0;
        this.validUntilTime = 0;
        this.state = 0;
        this.accountId = 0;
        this.statedBidQuantity = 0;
        this.statedOfferQuantity = 0;
        this.bidQuantity = 0;
        this.offerQuantity = 0;
    }

    /// ADR 066 (T-0614, section 4): writes the entry for the engine's snapshot.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(dealerSessionId);
        out.putLong(quoteId);
        out.putLong(bidPrice);
        out.putLong(askPrice);
        out.putLong(quantity);
        out.putInt(quoteType);
        out.putLong(validUntilTime);
        out.putInt(state);
        out.putInt(accountId);
        out.putLong(statedBidQuantity);
        out.putLong(statedOfferQuantity);
        out.putLong(bidQuantity);
        out.putLong(offerQuantity);
    }

    /// ADR 066: reads what [#write] wrote.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        dealerSessionId = in.getInt();
        quoteId = in.getLong();
        bidPrice = in.getLong();
        askPrice = in.getLong();
        quantity = in.getLong();
        quoteType = in.getInt();
        validUntilTime = in.getLong();
        state = in.getInt();
        accountId = in.getInt();
        statedBidQuantity = in.getLong();
        statedOfferQuantity = in.getLong();
        bidQuantity = in.getLong();
        offerQuantity = in.getLong();
    }

    /// Every field; the state digest's.
    @Override
    public String toString() {
        return dealerSessionId + "/" + quoteId + '/' + bidPrice + '/' + askPrice + '/' + quantity + '/' + quoteType
            + '/' + validUntilTime + '/' + state + '/' + accountId + '/' + statedBidQuantity + '/'
            + statedOfferQuantity + '/' + bidQuantity + '/' + offerQuantity;
    }
}
