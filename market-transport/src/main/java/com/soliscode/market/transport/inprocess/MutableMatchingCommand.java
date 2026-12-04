/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import com.soliscode.market.api.ClOrdIdWriter;
import com.soliscode.market.api.ExecInstFlagsWriter;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.ParticipantIdWriter;

/// Mutable POJO implementation of `MatchingCommand`.
///
/// Used by `InProcessTransport` (Topology A) and `TextCodec`.
/// Supports `.reset()` for object reuse without allocation.
///
/// Thread safety: NOT thread-safe. Single-threaded use assumed.
public class MutableMatchingCommand implements MatchingCommand, ParticipantIdWriter, ExecInstFlagsWriter,
        ClOrdIdWriter {

    private int commandType;
    private int sessionId;
    private int instrumentId;
    private long orderId;
    private int side;
    private int orderType;
    private int accountId;
    private int firmId;
    private int execInstFlags;
    private int participantId;
    private long price;
    private long stopPrice;
    private long quantity;
    private long displayQuantity;
    private long minQuantity;
    private int timeInForce;
    private long receiptTimestampNs;
    private String clOrdId = "";
    private byte pegType;
    private int pegOffset;
    private long pegLimitPrice;

    /// Creates a new mutable matching command with all fields zeroed.
    public MutableMatchingCommand() {}

    // --- MatchingCommand interface accessors ---

    @Override public int commandType()        { return commandType; }
    @Override public int sessionId()          { return sessionId; }
    @Override public int instrumentId()       { return instrumentId; }
    @Override public long orderId()           { return orderId; }
    @Override public int side()               { return side; }
    @Override public int orderType()          { return orderType; }
    @Override public int accountId()          { return accountId; }
    @Override public int firmId()             { return firmId; }
    @Override public int execInstFlags()      { return execInstFlags; }
    @Override public int participantId()      { return participantId; }
    @Override public long price()             { return price; }
    @Override public long stopPrice()         { return stopPrice; }
    @Override public long quantity()          { return quantity; }
    @Override public long displayQuantity()   { return displayQuantity; }
    @Override public long minQuantity()       { return minQuantity; }
    @Override public int timeInForce()       { return timeInForce; }
    @Override public long receiptTimestampNs(){ return receiptTimestampNs; }
    @Override public String clOrdId()         { return clOrdId; }
    @Override public byte pegType()           { return pegType; }
    @Override public int pegOffset()          { return pegOffset; }
    @Override public long pegLimitPrice()     { return pegLimitPrice; }

    // --- Fluent mutators ---

    /// Sets the command type.
    /// @param v the command type value
    /// @return this instance for chaining
    public MutableMatchingCommand commandType(final int v)        { this.commandType = v;        return this; }
    /// Sets the session ID.
    /// @param v the session ID
    /// @return this instance for chaining
    public MutableMatchingCommand sessionId(final int v)          { this.sessionId = v;          return this; }
    /// Sets the instrument ID.
    /// @param v the instrument ID
    /// @return this instance for chaining
    public MutableMatchingCommand instrumentId(final int v)       { this.instrumentId = v;       return this; }
    /// Sets the order ID.
    /// @param v the order ID
    /// @return this instance for chaining
    public MutableMatchingCommand orderId(final long v)           { this.orderId = v;            return this; }
    /// Sets the side.
    /// @param v the side value
    /// @return this instance for chaining
    public MutableMatchingCommand side(final int v)               { this.side = v;               return this; }
    /// Sets the order type.
    /// @param v the order type value
    /// @return this instance for chaining
    public MutableMatchingCommand orderType(final int v)          { this.orderType = v;          return this; }
    /// Sets the account ID.
    /// @param v the account ID
    /// @return this instance for chaining
    public MutableMatchingCommand accountId(final int v)          { this.accountId = v;          return this; }
    /// Sets the firm ID.
    /// @param v the firm ID
    /// @return this instance for chaining
    public MutableMatchingCommand firmId(final int v)             { this.firmId = v;             return this; }
    /// Sets the ExecInst bitmask (T-0044). Bit positions per
    /// `com.soliscode.market.api.features.ExecInstFlags`:
    /// AON=0, PDI=1, DNI=2, DNR=3, SUSPEND=4, CINB=5.
    /// @param v the ExecInst bitmask (`0` = no flags)
    /// @return this instance for chaining
    public MutableMatchingCommand execInstFlags(final int v)      { this.execInstFlags = v;      return this; }

    /// `ExecInstFlagsWriter` interface entry — same semantics as the
    /// fluent setter above but `void` so the session layer can stamp
    /// the bitmask through the market-api interface (without
    /// depending on `MutableMatchingCommand` directly).
    @Override
    public void setExecInstFlags(final int v) { this.execInstFlags = v; }
    /// Sets the participant ID (T-0062 / ADR 023 — stable per-participant
    /// identity for the matching-layer index).
    /// @param v the participant ID (`0` = system-driven command, no participant)
    /// @return this instance for chaining
    public MutableMatchingCommand participantId(final int v)      { this.participantId = v;      return this; }

    /// `ParticipantIdWriter` interface entry — same semantics as the
    /// fluent setter above but with a `void` return type so the session
    /// layer can stamp `participantId` through the market-api interface
    /// (without depending on `MutableMatchingCommand` directly).
    @Override
    public void setParticipantId(final int v) { this.participantId = v; }
    /// Sets the price.
    /// @param v the price in fixed-point representation
    /// @return this instance for chaining
    public MutableMatchingCommand price(final long v)             { this.price = v;              return this; }
    /// Sets the stop price.
    /// @param v the stop price in fixed-point representation
    /// @return this instance for chaining
    public MutableMatchingCommand stopPrice(final long v)         { this.stopPrice = v;          return this; }
    /// Sets the quantity.
    /// @param v the quantity
    /// @return this instance for chaining
    public MutableMatchingCommand quantity(final long v)          { this.quantity = v;           return this; }
    /// Sets the display quantity.
    /// @param v the display quantity
    /// @return this instance for chaining
    public MutableMatchingCommand displayQuantity(final long v)   { this.displayQuantity = v;    return this; }
    /// Sets the minimum quantity.
    /// @param v the minimum quantity
    /// @return this instance for chaining
    public MutableMatchingCommand minQuantity(final long v)       { this.minQuantity = v;        return this; }
    /// Sets the time-in-force wire value.
    /// @param v the time-in-force (0=DAY, 1=GTC, 6=GTD)
    /// @return this instance for chaining
    public MutableMatchingCommand timeInForce(final int v)        { this.timeInForce = v;        return this; }
    /// Sets the receipt timestamp in nanoseconds.
    /// @param v the receipt timestamp
    /// @return this instance for chaining
    public MutableMatchingCommand receiptTimestampNs(final long v){ this.receiptTimestampNs = v; return this; }
    /// Sets the client order ID.
    /// @param v the client order ID (null treated as empty)
    /// @return this instance for chaining
    public MutableMatchingCommand clOrdId(final String v)         { this.clOrdId = v != null ? v : ""; return this; }

    @Override
    public void setClOrdId(final String v) {
        clOrdId(v);
    }
    /// Sets the peg type wire value.
    /// @param v the peg type (0=NONE, 1=BID_PEG, 2=ASK_PEG, 3=MID_PEG, 4=MARKET_PEG)
    /// @return this instance for chaining
    public MutableMatchingCommand pegType(final byte v)           { this.pegType = v;           return this; }
    /// Sets the peg offset (signed tick offset; 0 = no offset).
    /// @param v the peg offset in ticks
    /// @return this instance for chaining
    public MutableMatchingCommand pegOffset(final int v)          { this.pegOffset = v;         return this; }
    /// Sets the peg limit price cap (fixed-point × 10,000; 0 = no cap).
    /// @param v the cap price
    /// @return this instance for chaining
    public MutableMatchingCommand pegLimitPrice(final long v)     { this.pegLimitPrice = v;     return this; }

    /// Resets all fields to zero / empty for object reuse.
    public void reset() {
        commandType = 0;
        sessionId = 0;
        instrumentId = 0;
        orderId = 0;
        side = 0;
        orderType = 0;
        accountId = 0;
        firmId = 0;
        execInstFlags = 0;
        participantId = 0;
        price = 0;
        stopPrice = 0;
        quantity = 0;
        displayQuantity = 0;
        minQuantity = 0;
        timeInForce = 0;
        receiptTimestampNs = 0;
        clOrdId = "";
        pegType = 0;
        pegOffset = 0;
        pegLimitPrice = 0;
    }

    @Override
    public String toString() {
        return "MutableMatchingCommand{commandType=" + commandType
            + ", sessionId=" + sessionId
            + ", instrumentId=" + instrumentId
            + ", orderId=" + orderId
            + ", side=" + side
            + ", orderType=" + orderType
            + ", price=" + price
            + ", quantity=" + quantity + "}";
    }
}
