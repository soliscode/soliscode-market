/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Mutable POJO tracking a single fill in the matching layer's fill index.
/// Pooled by `FillEntryPool`. Approximately 56 bytes per instance.
///
/// Thread safety: NOT thread-safe. Single-threaded access on matching thread.
public final class FillEntry {

    long fillId;
    long buyOrderId;
    long sellOrderId;
    long fillPrice;
    long fillQty;
    boolean busted;
    int instrumentId;
    int buyAccountId;
    int sellAccountId;
    int buySessionId;
    int sellSessionId;

    /// Creates an uninitialized fill entry (call `reset()` before use).
    public FillEntry() {}

    /// Returns the fill ID.
    ///
    /// @return the fill ID
    public long fillId()           { return fillId; }

    /// Returns the buy-side order ID.
    ///
    /// @return the buy order ID
    public long buyOrderId()       { return buyOrderId; }

    /// Returns the sell-side order ID.
    ///
    /// @return the sell order ID
    public long sellOrderId()      { return sellOrderId; }

    /// Returns the fill price (fixed-point x 10,000).
    ///
    /// @return the fill price
    public long fillPrice()        { return fillPrice; }

    /// Returns the fill quantity.
    ///
    /// @return the fill quantity
    public long fillQty()          { return fillQty; }

    /// Returns whether this fill has been busted.
    ///
    /// @return `true` if busted
    public boolean busted()        { return busted; }

    /// Sets the fill ID.
    ///
    /// @param v the fill ID
    public void fillId(final long v)           { this.fillId = v; }

    /// Sets the buy-side order ID.
    ///
    /// @param v the buy order ID
    public void buyOrderId(final long v)       { this.buyOrderId = v; }

    /// Sets the sell-side order ID.
    ///
    /// @param v the sell order ID
    public void sellOrderId(final long v)      { this.sellOrderId = v; }

    /// Sets the fill price.
    ///
    /// @param v the fill price (fixed-point x 10,000)
    public void fillPrice(final long v)        { this.fillPrice = v; }

    /// Sets the fill quantity.
    ///
    /// @param v the fill quantity
    public void fillQty(final long v)          { this.fillQty = v; }

    /// Sets the busted flag.
    ///
    /// @param v `true` to mark as busted
    public void busted(final boolean v)        { this.busted = v; }

    /// T-0271: the fill's instrument and the accounts of its two orders, for its bust or
    /// correction events.
    ///
    /// @param instrumentIdArg the instrument
    /// @param buyAccountIdArg the buying order's account
    /// @param sellAccountIdArg the selling order's account
    public void attribution(final int instrumentIdArg, final int buyAccountIdArg, final int sellAccountIdArg) {
        this.instrumentId = instrumentIdArg;
        this.buyAccountId = buyAccountIdArg;
        this.sellAccountId = sellAccountIdArg;
    }

    /// T-0522 (ADR 057, section 2): the sessions of the fill's two orders, which its bust or
    /// correction events carry (the orders are usually closed by then).
    ///
    /// @param buySessionIdArg the buying order's session
    /// @param sellSessionIdArg the selling order's session
    public void sessions(final int buySessionIdArg, final int sellSessionIdArg) {
        this.buySessionId = buySessionIdArg;
        this.sellSessionId = sellSessionIdArg;
    }

    /// T-0522: the buying order's session, 0 if not known.
    ///
    /// @return the session
    public int buySessionId()      { return buySessionId; }

    /// T-0522: the selling order's session, 0 if not known.
    ///
    /// @return the session
    public int sellSessionId()     { return sellSessionId; }

    /// T-0271: the fill's instrument, 0 if not known.
    ///
    /// @return the instrument id
    public int instrumentId()      { return instrumentId; }

    /// T-0271: the buying order's account, 0 if not known.
    ///
    /// @return the account id
    public int buyAccountId()      { return buyAccountId; }

    /// T-0271: the selling order's account, 0 if not known.
    ///
    /// @return the account id
    public int sellAccountId()     { return sellAccountId; }

    /// Resets all fields for pool reuse.
    public void reset() {
        instrumentId = 0;
        buyAccountId = 0;
        sellAccountId = 0;
        buySessionId = 0;
        sellSessionId = 0;
        fillId = 0;
        buyOrderId = 0;
        sellOrderId = 0;
        fillPrice = 0;
        fillQty = 0;
        busted = false;
    }
}
