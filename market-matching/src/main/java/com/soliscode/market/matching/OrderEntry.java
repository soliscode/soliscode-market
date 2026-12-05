/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Value object representing a resting order in the `OrderBook`. Pooled by `OrderEntryPool`.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the owning
/// `InstrumentProcessor`.
public final class OrderEntry {

    private long orderId;
    // fixed-point x 10,000
    private long price;
    // current resting quantity
    private long quantity;
    // monotonic nanosecond timestamp for FIFO priority
    private long entryNanos;
    // for SMP detection
    private int accountId;
    // T-0522: the order's session, for its events
    private int sessionId;
    // for firm-level SMP detection
    private int firmId;
    // iceberg display clip; 0 = non-iceberg
    private long displayQty;
    /// Minimum fill quantity; 0 = not specified.
    private long minQty;
    /// `OrderType.wireValue()` for this resting order. Set on book insertion;
    /// consulted by the auction strategies via `AuctionPriceUtil.effectivePriceFor`
    /// to identify MOO/MOC entries during the uncross sweep (F-035 / Rule OT-3).
    private int orderType;
    /// `Side.wireValue()` of the originating command. Used by the
    /// STAGED `AuctionPendingQueue` drain path to route the entry into
    /// the correct book (bids vs asks) when no `OrderState` has been
    /// registered yet (`OrderManager` only sees the order at drain
    /// time). Set by `AuctionTifSupport` when staging an MOO / LOO /
    /// MOC / LOC into the queue. Sentinel value `-1` means "not set"
    /// (since `Side.BUY` happens to map to wire value `0`).
    private int side = -1;

    /// Creates an uninitialized order entry (call `reset()` before use).
    public OrderEntry() {}

    // -------------------------------------------------------------------------
    // Accessors
    // -------------------------------------------------------------------------

    /// Returns the order ID.
    ///
    /// @return the order ID
    public long orderId()      { return orderId; }

    /// Returns the price (fixed-point x 10,000).
    ///
    /// @return the price
    public long price()        { return price; }

    /// Returns the current resting quantity.
    ///
    /// @return the quantity
    public long quantity()     { return quantity; }

    /// Returns the entry timestamp in nanoseconds.
    ///
    /// @return the entry nanos
    public long entryNanos()   { return entryNanos; }

    /// Returns the account ID (for SMP detection).
    ///
    /// @return the account ID
    public int accountId()     { return accountId; }

    /// T-0522 (ADR 057, section 2): the session of the order, which its events carry.
    ///
    /// @return the session, 0 if not set
    public int sessionId()     { return sessionId; }

    /// Returns the firm ID (for SMP detection).
    ///
    /// @return the firm ID
    public int firmId()        { return firmId; }

    /// Returns the iceberg display clip; 0 = non-iceberg.
    ///
    /// @return the display quantity
    public long displayQty()   { return displayQty; }

    /// Returns the minimum fill quantity; 0 = not specified.
    ///
    /// @return the minimum quantity
    public long minQty()       { return minQty; }

    /// Returns the `OrderType.wireValue()` for this resting order.
    ///
    /// @return the order-type wire value
    public int orderType()     { return orderType; }

    /// Returns the originating `Side.wireValue()` for this entry.
    ///
    /// @return the side wire value
    public int side()          { return side; }

    // -------------------------------------------------------------------------
    // Mutators
    // -------------------------------------------------------------------------

    /// Sets the order ID.
    ///
    /// @param v the order ID
    /// @return this entry for chaining
    public OrderEntry orderId(final long v)    { this.orderId = v;    return this; }

    /// Sets the price.
    ///
    /// @param v the price (fixed-point x 10,000)
    /// @return this entry for chaining
    public OrderEntry price(final long v)      { this.price = v;      return this; }

    /// Sets the resting quantity.
    ///
    /// @param v the quantity
    /// @return this entry for chaining
    public OrderEntry quantity(final long v)   { this.quantity = v;   return this; }

    /// Sets the entry timestamp.
    ///
    /// @param v the entry nanos
    /// @return this entry for chaining
    public OrderEntry entryNanos(final long v) { this.entryNanos = v; return this; }

    /// Sets the account ID.
    ///
    /// @param v the account ID
    /// @return this entry for chaining
    public OrderEntry accountId(final int v)   { this.accountId = v;  return this; }

    /// Sets the session (T-0522).
    ///
    /// @param v the session
    /// @return this entry for chaining
    public OrderEntry sessionId(final int v)   { this.sessionId = v;  return this; }

    /// Sets the firm ID.
    ///
    /// @param v the firm ID
    /// @return this entry for chaining
    public OrderEntry firmId(final int v)      { this.firmId = v;     return this; }

    /// Sets the iceberg display clip.
    ///
    /// @param v the display quantity
    /// @return this entry for chaining
    public OrderEntry displayQty(final long v) { this.displayQty = v; return this; }

    /// Sets the minimum fill quantity.
    ///
    /// @param v the minimum quantity
    /// @return this entry for chaining
    public OrderEntry minQty(final long v)     { this.minQty = v;     return this; }

    /// Sets the order-type wire value.
    ///
    /// @param v the `OrderType.wireValue()`
    /// @return this entry for chaining
    public OrderEntry orderType(final int v)   { this.orderType = v;  return this; }

    /// Sets the originating `Side.wireValue()`.
    ///
    /// @param v the `Side.wireValue()`
    /// @return this entry for chaining
    public OrderEntry side(final int v)        { this.side = v;       return this; }

    /// Resets all fields to zero for pool reuse.
    public void reset() {
        orderId = 0;
        price = 0;
        quantity = 0;
        entryNanos = 0;
        accountId = 0;
        sessionId = 0;
        firmId = 0;
        displayQty = 0;
        minQty = 0;
        orderType = 0;
        side = -1;
    }

    @Override
    public String toString() {
        return "OrderEntry{orderId=" + orderId
            + ", price=" + price
            + ", quantity=" + quantity
            + ", displayQty=" + displayQty + "}";
    }
}
