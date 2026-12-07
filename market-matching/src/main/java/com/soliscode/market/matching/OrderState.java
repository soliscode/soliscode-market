/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.util.Arrays;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;

/// Minimal per-order lifecycle record maintained by the matching layer.
///
/// Extended with `firmId` and `accountId` fields for kill-switch
/// index maintenance at order termination time (Feature 020). Extended with iceberg
/// fields (Feature 023).
///
/// Thread safety: NOT thread-safe. Single-threaded access guaranteed by the
/// owning `InstrumentProcessor`.
public final class OrderState {

    /// Status: order is active/working.
    public static final int WORKING   = 0;
    /// Status: order is fully filled.
    public static final int FILLED    = 1;
    /// Status: order is cancelled.
    public static final int CANCELLED = 2;

    private long orderId;
    private int sessionId;
    // Side.wireValue()
    private int side;
    // OrderType.wireValue()
    private int orderType;
    // resting price (0 for stop orders)
    private long price;
    private long leavesQty;
    private long cumQty;
    // WORKING, FILLED, CANCELLED
    private int status;
    // TimeInForce wire value (0=DAY, 1=GTC, 6=GTD)
    private int timeInForce;
    // Feature 020: for firmOrders index
    private int firmId;
    // Feature 020: for accountOrders index
    private int accountId;
    // T-0062 / ADR 023: stable per-participant identifier for the
    // `participantOrders` index (decoupled from the volatile sessionId).
    // 0 = sentinel (no participantId; the index key falls back to sessionId).
    private int participantId;

    /// Feature 023 — Iceberg fields
    /// configured clip size; 0 = non-iceberg
    private long displayQty;
    // current hidden reserve; decremented on each refill
    private long hiddenQty;
    /// true when displayQty > 0
    private boolean isIceberg;
    // DISPLAY_FIRST mode only: clip consumed, refill deferred
    private boolean pendingRefill;
    /// holds the OrderEntry during DISPLAY_FIRST pending window
    private @Nullable OrderEntry pendingRefillEntry;

    /// T-0044 — All-Or-None (AON) facility
    /// `true` when this order is parked in the AON re-evaluation facility
    /// (off-ladder). The order is NOT in the order book; it is re-evaluated
    /// on every contra-side book change and only fills if the entire
    /// `leavesQty` can match in a single sweep.
    private boolean aonResting;

    /// Feature 025 — Peg fields
    /// PegType.wireValue; 0=NONE for non-peg orders
    private byte pegType;
    // signed tick offset; 0 = no offset
    private int pegOffset;
    // price cap fixed-point x 10,000; 0 = no cap
    private long pegLimitPrice;
    /// true when in DormantPegList rather than order book
    private boolean isDormant;
    // position in pegIndex sub-array; -1 when not indexed
    private int pegIndexSlot = -1;

    /// T-0606 (ADR 064, section 1): the order's current `ClOrdID` as bytes (set when it is entered and by
    /// each cancel/replace), and its `ExecInst` flags, which every fill of the order carries. Made once with
    /// the pooled state, so nothing is allocated for them on the order path.
    private final byte[] clOrdId = new byte[MatchingEvent.CL_ORD_ID_BYTES];
    private int clOrdIdLength;
    private int execInstFlags;

    /// Creates an uninitialized order state (call `reset()` before use).
    public OrderState() {}

    /// T-0606: takes the order's `ClOrdID` and `ExecInst` flags from its command (a new order, or a
    /// cancel/replace, whose own `ClOrdID` becomes the order's).
    ///
    /// @param command the command
    /// @return this state
    public OrderState identityFrom(final MatchingCommand command) {
        clOrdIdLength = command.clOrdIdBytes(clOrdId);
        // Zero the rest, so that a snapshot of the slot is the same on every member however the state was reused.
        Arrays.fill(clOrdId, clOrdIdLength, clOrdId.length, (byte) 0);
        execInstFlags = command.execInstFlags();
        return this;
    }

    /// T-0606: sets how many of [#clOrdIdBytes()] are the `ClOrdID`, and the `ExecInst` flags (a snapshot's,
    /// read into the bytes directly).
    ///
    /// @param length how many
    /// @param flags the flags
    /// @return this state
    OrderState identity(final int length, final int flags) {
        clOrdIdLength = length;
        execInstFlags = flags;
        return this;
    }

    /// T-0606: the order's `ClOrdID` bytes; the first [#clOrdIdLength()] are set.
    ///
    /// @return the bytes, not to be changed
    byte[] clOrdIdBytes() {
        return clOrdId;
    }

    /// T-0606: how many of [#clOrdIdBytes()] are set.
    ///
    /// @return the length
    public int clOrdIdLength() {
        return clOrdIdLength;
    }

    /// T-0606: the order's `ExecInst` flags.
    ///
    /// @return the flags
    public int execInstFlags() {
        return execInstFlags;
    }

    // -------------------------------------------------------------------------
    // Accessors
    // -------------------------------------------------------------------------

    /// Returns the order ID.
    ///
    /// @return the order ID
    public long orderId()     { return orderId; }

    /// Returns the session ID.
    ///
    /// @return the session ID
    public int sessionId()    { return sessionId; }

    /// Returns the side wire value.
    ///
    /// @return the side
    public int side()         { return side; }

    /// Returns the order type wire value.
    ///
    /// @return the order type
    public int orderType()    { return orderType; }

    /// Returns the resting price.
    ///
    /// @return the price (fixed-point x 10,000)
    public long price()       { return price; }

    /// Returns the leaves quantity.
    ///
    /// @return the remaining quantity
    public long leavesQty()   { return leavesQty; }

    /// Returns the cumulative filled quantity.
    ///
    /// @return the cumulative quantity
    public long cumQty()      { return cumQty; }

    /// Returns the status (WORKING, FILLED, CANCELLED).
    ///
    /// @return the status code
    public int status()       { return status; }

    /// Returns the time-in-force wire value.
    ///
    /// @return the time-in-force (0=DAY, 1=GTC, 6=GTD)
    public int timeInForce()  { return timeInForce; }

    /// Returns the firm ID.
    ///
    /// @return the firm ID
    public int firmId()       { return firmId; }
    /// Returns the stable participant ID used by the matching layer's
    /// `participantOrders` index.
    ///
    /// @return the stable participantId for the `participantOrders` index (0 = no participant)
    public int participantId() { return participantId; }

    /// Returns the account ID.
    ///
    /// @return the account ID
    public int accountId()    { return accountId; }

    /// Returns the iceberg display clip; 0 = non-iceberg.
    ///
    /// @return the display quantity
    public long displayQty()  { return displayQty; }

    /// Returns the hidden reserve quantity.
    ///
    /// @return the hidden quantity
    public long hiddenQty()   { return hiddenQty; }

    /// Returns `true` if this is an iceberg order.
    ///
    /// @return `true` if iceberg
    public boolean isIceberg() { return isIceberg; }

    /// Returns `true` if a refill is pending (DISPLAY_FIRST).
    ///
    /// @return `true` if pending refill
    public boolean pendingRefill() { return pendingRefill; }

    /// Returns the pending refill entry, or `null`.
    ///
    /// @return the pending refill `OrderEntry`
    public @Nullable OrderEntry pendingRefillEntry() {
        return pendingRefillEntry;
    }

    /// Returns the peg type wire value.
    ///
    /// @return the peg type
    public byte pegType()     { return pegType; }

    /// Returns the peg offset in ticks.
    ///
    /// @return the peg offset
    public int pegOffset()    { return pegOffset; }

    /// Returns the peg limit price (cap).
    ///
    /// @return the peg limit price
    public long pegLimitPrice() { return pegLimitPrice; }

    /// Returns `true` if the order is dormant.
    ///
    /// @return `true` if dormant
    public boolean isDormant() { return isDormant; }

    /// Returns the peg index slot.
    ///
    /// @return the peg index slot
    public int pegIndexSlot() { return pegIndexSlot; }

    /// Returns `true` if this order is parked in the AON re-evaluation facility.
    /// @return `true` when parked off-ladder pending full-fill (T-0044)
    public boolean aonResting() { return aonResting; }

    // -------------------------------------------------------------------------
    // Mutators
    // -------------------------------------------------------------------------

    /// Sets the order ID.
    ///
    /// @param v the order ID
    /// @return this state for chaining
    public OrderState orderId(final long v)     { this.orderId = v;     return this; }

    /// Sets the session ID.
    ///
    /// @param v the session ID
    /// @return this state for chaining
    public OrderState sessionId(final int v)    { this.sessionId = v;   return this; }

    /// Sets the side.
    ///
    /// @param v the side wire value
    /// @return this state for chaining
    public OrderState side(final int v)         { this.side = v;        return this; }

    /// Sets the order type.
    ///
    /// @param v the order type wire value
    /// @return this state for chaining
    public OrderState orderType(final int v)    { this.orderType = v;   return this; }

    /// Sets the price.
    ///
    /// @param v the price (fixed-point x 10,000)
    /// @return this state for chaining
    public OrderState price(final long v)       { this.price = v;       return this; }

    /// Sets the leaves quantity.
    ///
    /// @param v the remaining quantity
    /// @return this state for chaining
    public OrderState leavesQty(final long v)   { this.leavesQty = v;   return this; }

    /// Sets the cumulative filled quantity.
    ///
    /// @param v the cumulative quantity
    /// @return this state for chaining
    public OrderState cumQty(final long v)      { this.cumQty = v;      return this; }

    /// Sets the status code.
    ///
    /// @param v the status (WORKING, FILLED, CANCELLED)
    /// @return this state for chaining
    public OrderState status(final int v)       { this.status = v;      return this; }

    /// Sets the time-in-force wire value.
    ///
    /// @param v the time-in-force (0=DAY, 1=GTC, 6=GTD)
    /// @return this state for chaining
    public OrderState timeInForce(final int v)  { this.timeInForce = v; return this; }

    /// Sets the firm ID.
    ///
    /// @param v the firm ID
    /// @return this state for chaining
    public OrderState firmId(final int v)       { this.firmId = v;      return this; }
    /// Sets the stable participantId for the `participantOrders` index (T-0062).
    /// @param v the participantId (0 = no participant)
    /// @return this
    public OrderState participantId(final int v) { this.participantId = v; return this; }

    /// Sets the account ID.
    ///
    /// @param v the account ID
    /// @return this state for chaining
    public OrderState accountId(final int v)    { this.accountId = v;   return this; }

    /// Sets the display quantity (marks as iceberg if > 0).
    ///
    /// @param v the display quantity
    /// @return this state for chaining
    public OrderState displayQty(final long v)  {
        this.displayQty = v;
        this.isIceberg = v > 0;
        return this;
    }

    /// Sets the hidden reserve quantity.
    ///
    /// @param v the hidden quantity
    /// @return this state for chaining
    public OrderState hiddenQty(final long v)   { this.hiddenQty = v;   return this; }

    /// Sets the pending refill flag.
    ///
    /// @param v `true` if a refill is pending
    /// @return this state for chaining
    public OrderState pendingRefill(final boolean v) {
        this.pendingRefill = v;
        return this;
    }

    /// Sets the pending refill entry.
    ///
    /// @param v the `OrderEntry` awaiting refill
    /// @return this state for chaining
    public OrderState pendingRefillEntry(final OrderEntry v) {
        this.pendingRefillEntry = v;
        return this;
    }

    /// Sets the peg type.
    ///
    /// @param v the peg type wire value
    /// @return this state for chaining
    public OrderState pegType(final byte v)     { this.pegType = v;       return this; }

    /// Sets the peg offset.
    ///
    /// @param v the peg offset in ticks
    /// @return this state for chaining
    public OrderState pegOffset(final int v)    { this.pegOffset = v;     return this; }

    /// Sets the peg limit price.
    ///
    /// @param v the peg limit price
    /// @return this state for chaining
    public OrderState pegLimitPrice(final long v) {
        this.pegLimitPrice = v;
        return this;
    }

    /// Sets the dormant flag.
    ///
    /// @param v `true` if dormant
    /// @return this state for chaining
    public OrderState isDormant(final boolean v) { this.isDormant = v;     return this; }

    /// Sets the peg index slot.
    ///
    /// @param v the peg index slot
    /// @return this state for chaining
    public OrderState pegIndexSlot(final int v) { this.pegIndexSlot = v;  return this; }

    /// Marks this order as parked in / released from the AON facility (T-0044).
    /// @param v `true` to park, `false` to release
    /// @return this state for chaining
    public OrderState aonResting(final boolean v) { this.aonResting = v;  return this; }

    /// Resets all fields for pool reuse. Must clear all iceberg fields.
    public void reset() {
        orderId = 0;
        sessionId = 0;
        side = 0;
        orderType = 0;
        timeInForce = 0;
        price = 0;
        leavesQty = 0;
        cumQty = 0;
        status = WORKING;
        firmId = 0;
        accountId = 0;
        participantId = 0;
        displayQty = 0;
        hiddenQty = 0;
        isIceberg = false;
        pendingRefill = false;
        pendingRefillEntry = null;
        pegType = 0;
        pegOffset = 0;
        pegLimitPrice = 0;
        isDormant = false;
        pegIndexSlot = -1;
        aonResting = false;
        clOrdIdLength = 0;
        Arrays.fill(clOrdId, (byte) 0);
        execInstFlags = 0;
    }
}
