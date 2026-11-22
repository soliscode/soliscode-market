/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

/// Value object representing a resting stop or stop-limit order in the `StopList`.
/// Pooled by `StopEntryPool`.
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the owning
/// `InstrumentProcessor`.
public final class StopEntry {

    /// State: stop order is resting.
    public static final int RESTING           = 0;
    /// State: stop was triggered, pending submission.
    public static final int TRIGGERED_PENDING = 1;
    /// State: stop order was removed.
    public static final int REMOVED           = 2;

    private long orderId;
    // trigger price (fixed-point x 10,000)
    private long stopPrice;
    // STOP (4) or STOP_LIMIT (5) — OrderType.wireValue()
    private int orderType;
    // for StopLimit: limit price after conversion
    private long limitPrice;
    // 0=Buy, 1=Sell — Side.wireValue()
    private int side;
    // full total quantity
    private long quantity;
    // carried into synthetic command for SMP
    private int accountId;
    // carried into synthetic command for SMP
    private int firmId;
    // for routing synthetic events
    private int sessionId;
    // RESTING, TRIGGERED_PENDING, REMOVED
    private int state;
    // tiebreaker within a price level
    private long entryNanos;
    // Feature 023: iceberg display clip; 0 = non-iceberg stop-limit
    private long displayQty;
    // Feature 024: minimum fill qty; carried into synthetic command; 0 = not specified
    private long minQty;

    /// Creates an uninitialized stop entry (call `reset()` before use).
    public StopEntry() {}

    // -------------------------------------------------------------------------
    // Accessors
    // -------------------------------------------------------------------------

    /// Returns the order ID.
    ///
    /// @return the order ID
    public long orderId()    { return orderId; }

    /// Returns the trigger price.
    ///
    /// @return the trigger price
    public long stopPrice()  { return stopPrice; }

    /// Returns the order type wire value.
    ///
    /// @return the order type
    public int orderType()   { return orderType; }

    /// Returns the limit price after conversion.
    ///
    /// @return the limit price
    public long limitPrice() { return limitPrice; }

    /// Returns the side wire value.
    ///
    /// @return the side
    public int side()        { return side; }

    /// Returns the total quantity.
    ///
    /// @return the quantity
    public long quantity()   { return quantity; }

    /// Returns the account ID.
    ///
    /// @return the account ID
    public int accountId()   { return accountId; }

    /// Returns the firm ID.
    ///
    /// @return the firm ID
    public int firmId()      { return firmId; }

    /// Returns the session ID.
    ///
    /// @return the session ID
    public int sessionId()   { return sessionId; }

    /// Returns the entry state code.
    ///
    /// @return the state
    public int state()       { return state; }

    /// Returns the entry timestamp in nanoseconds.
    ///
    /// @return the entry nanos
    public long entryNanos() { return entryNanos; }

    /// Returns the iceberg display clip.
    ///
    /// @return the display quantity
    public long displayQty() { return displayQty; }

    /// Returns the minimum fill quantity.
    ///
    /// @return the min quantity
    public long minQty()     { return minQty; }

    // -------------------------------------------------------------------------
    // Mutators
    // -------------------------------------------------------------------------

    /// Sets the order ID.
    ///
    /// @param v the order ID
    /// @return this entry for chaining
    public StopEntry orderId(final long v)    { this.orderId = v;    return this; }

    /// Sets the trigger price.
    ///
    /// @param v the trigger price
    /// @return this entry for chaining
    public StopEntry stopPrice(final long v)  { this.stopPrice = v;  return this; }

    /// Sets the order type wire value.
    ///
    /// @param v the order type
    /// @return this entry for chaining
    public StopEntry orderType(final int v)   { this.orderType = v;  return this; }

    /// Sets the limit price.
    ///
    /// @param v the limit price
    /// @return this entry for chaining
    public StopEntry limitPrice(final long v) { this.limitPrice = v; return this; }

    /// Sets the side wire value.
    ///
    /// @param v the side
    /// @return this entry for chaining
    public StopEntry side(final int v)        { this.side = v;       return this; }

    /// Sets the total quantity.
    ///
    /// @param v the quantity
    /// @return this entry for chaining
    public StopEntry quantity(final long v)   { this.quantity = v;   return this; }

    /// Sets the account ID.
    ///
    /// @param v the account ID
    /// @return this entry for chaining
    public StopEntry accountId(final int v)   { this.accountId = v;  return this; }

    /// Sets the firm ID.
    ///
    /// @param v the firm ID
    /// @return this entry for chaining
    public StopEntry firmId(final int v)      { this.firmId = v;     return this; }

    /// Sets the session ID.
    ///
    /// @param v the session ID
    /// @return this entry for chaining
    public StopEntry sessionId(final int v)   { this.sessionId = v;  return this; }

    /// Sets the state code.
    ///
    /// @param v the state
    /// @return this entry for chaining
    public StopEntry state(final int v)       { this.state = v;      return this; }

    /// Sets the entry timestamp.
    ///
    /// @param v the entry nanos
    /// @return this entry for chaining
    public StopEntry entryNanos(final long v) { this.entryNanos = v; return this; }

    /// Sets the display quantity.
    ///
    /// @param v the display quantity
    /// @return this entry for chaining
    public StopEntry displayQty(final long v) { this.displayQty = v; return this; }

    /// Sets the minimum fill quantity.
    ///
    /// @param v the min quantity
    /// @return this entry for chaining
    public StopEntry minQty(final long v)    { this.minQty = v;    return this; }

    /// Resets all fields for pool reuse. Must clear displayQty and minQty.
    public void reset() {
        orderId = 0;
        stopPrice = 0;
        orderType = 0;
        limitPrice = 0;
        side = 0;
        quantity = 0;
        accountId = 0;
        firmId = 0;
        sessionId = 0;
        state = RESTING;
        entryNanos = 0;
        displayQty = 0;
        minQty = 0;
    }

    @Override
    public String toString() {
        return "StopEntry{orderId=" + orderId
            + ", stopPrice=" + stopPrice
            + ", side=" + side
            + ", state=" + state + "}";
    }
}
