/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.inprocess;

import com.soliscode.market.api.MatchingEvent;

/// Mutable POJO implementation of `MatchingEvent`.
///
/// Pre-allocated and reused per `InstrumentProcessor`. Supports `.reset()`
/// for object reuse without allocation.
///
/// Thread safety: NOT thread-safe. Single-threaded use assumed.
public class MutableMatchingEvent implements MatchingEvent {

    private int eventType;
    private long orderId;
    private int execType;
    private long fillPrice;
    private long fillQuantity;
    private long leavesQuantity;
    private long cumulativeQuantity;
    private long eventSeqNo;
    private long receiptTimestampNs;
    private long executionTimestampNs;
    private String clOrdId = "";
    private long fillId;
    private int refusedCommandType;
    private int refusalReason;
    private long streamEventId;
    private long logIncarnation;
    private int instrumentId;
    private int side;
    private int accountId;
    private boolean replaceFill;
    private int sessionId;
    /// T-0606 (ADR 064): a fill's order's `ClOrdID` as bytes (copied without a `String`), firm and flags.
    private final byte[] clOrdIdBytes = new byte[MatchingEvent.CL_ORD_ID_BYTES];
    private int clOrdIdLength;
    private int firmId;
    private int execInstFlags;

    /// Creates a new mutable matching event with all fields zeroed.
    public MutableMatchingEvent() {}

    // --- MatchingEvent interface accessors ---

    @Override public int eventType()              { return eventType; }
    @Override public long orderId()               { return orderId; }
    @Override public int execType()               { return execType; }
    @Override public long fillPrice()             { return fillPrice; }
    @Override public long fillQuantity()          { return fillQuantity; }
    @Override public long leavesQuantity()        { return leavesQuantity; }
    @Override public long cumulativeQuantity()    { return cumulativeQuantity; }
    @Override public long eventSeqNo()            { return eventSeqNo; }
    @Override public long receiptTimestampNs()    { return receiptTimestampNs; }
    @Override public long executionTimestampNs()  { return executionTimestampNs; }
    /// The `ClOrdID`; one copied as bytes is made into a `String` here, when asked for.
    @Override public String clOrdId() {
        if (clOrdIdLength == 0 || !clOrdId.isEmpty()) {
            return clOrdId;
        }
        return new String(clOrdIdBytes, 0, clOrdIdLength, java.nio.charset.StandardCharsets.US_ASCII);
    }
    @Override public int clOrdIdBytes(final byte[] dst) {
        if (clOrdIdLength == 0) {
            return MatchingEvent.asciiInto(clOrdId, dst);
        }
        int n = Math.min(clOrdIdLength, dst.length);
        System.arraycopy(clOrdIdBytes, 0, dst, 0, n);
        return n;
    }
    @Override public int firmId()                 { return firmId; }
    @Override public int execInstFlags()          { return execInstFlags; }
    @Override public long fillId()                { return fillId; }
    @Override public int refusedCommandType()     { return refusedCommandType; }
    @Override public int refusalReason()          { return refusalReason; }
    @Override public long streamEventId()         { return streamEventId; }
    @Override public long logIncarnation()        { return logIncarnation; }
    @Override public int instrumentId()           { return instrumentId; }
    @Override public int side()                   { return side; }
    @Override public int accountId()              { return accountId; }
    @Override public boolean isReplaceFill()      { return replaceFill; }
    @Override public int sessionId()              { return sessionId; }

    // --- Fluent mutators ---

    /// Sets the event type.
    /// @param v the event type value
    /// @return this instance for chaining
    public MutableMatchingEvent eventType(final int v)             { this.eventType = v;             return this; }
    /// Sets the order ID.
    /// @param v the order ID
    /// @return this instance for chaining
    public MutableMatchingEvent orderId(final long v)              { this.orderId = v;               return this; }
    /// Sets the execution type.
    /// @param v the exec type value
    /// @return this instance for chaining
    public MutableMatchingEvent execType(final int v)              { this.execType = v;              return this; }
    /// Sets the fill price.
    /// @param v the fill price in fixed-point representation
    /// @return this instance for chaining
    public MutableMatchingEvent fillPrice(final long v)            { this.fillPrice = v;             return this; }
    /// Sets the fill quantity.
    /// @param v the fill quantity
    /// @return this instance for chaining
    public MutableMatchingEvent fillQuantity(final long v)         { this.fillQuantity = v;          return this; }
    /// Sets the leaves quantity.
    /// @param v the remaining quantity
    /// @return this instance for chaining
    public MutableMatchingEvent leavesQuantity(final long v)       { this.leavesQuantity = v;        return this; }
    /// Sets the cumulative quantity.
    /// @param v the cumulative filled quantity
    /// @return this instance for chaining
    public MutableMatchingEvent cumulativeQuantity(final long v)   { this.cumulativeQuantity = v;    return this; }
    /// Sets the event sequence number.
    /// @param v the sequence number
    /// @return this instance for chaining
    public MutableMatchingEvent eventSeqNo(final long v)           { this.eventSeqNo = v;            return this; }
    /// Sets the receipt timestamp in nanoseconds.
    /// @param v the receipt timestamp
    /// @return this instance for chaining
    public MutableMatchingEvent receiptTimestampNs(final long v)   { this.receiptTimestampNs = v;    return this; }
    /// Sets the execution timestamp in nanoseconds.
    /// @param v the execution timestamp
    /// @return this instance for chaining
    public MutableMatchingEvent executionTimestampNs(final long v) { this.executionTimestampNs = v;  return this; }
    /// Sets the client order ID.
    /// @param v the client order ID (null treated as empty)
    /// @return this instance for chaining
    public MutableMatchingEvent clOrdId(final String v) {
        this.clOrdId = v != null ? v : "";
        this.clOrdIdLength = 0;
        return this;
    }

    /// T-0606: one byte of the `ClOrdID`, read without a `String` (an event log's entry).
    /// @param index the byte's place, below [MatchingEvent#CL_ORD_ID_BYTES]
    /// @param b the byte
    /// @return this instance for chaining
    public MutableMatchingEvent clOrdIdByte(final int index, final byte b) {
        clOrdIdBytes[index] = b;
        return this;
    }

    /// T-0606: how many of the bytes set by [#clOrdIdByte] are the `ClOrdID`.
    /// @param length the length
    /// @return this instance for chaining
    public MutableMatchingEvent clOrdIdLength(final int length) {
        this.clOrdId = "";
        this.clOrdIdLength = length;
        return this;
    }

    /// T-0606: sets a fill's order's firm and `ExecInst` flags.
    /// @param firm the firm
    /// @param flags the flags
    /// @return this instance for chaining
    public MutableMatchingEvent order(final int firm, final int flags) {
        this.firmId = firm;
        this.execInstFlags = flags;
        return this;
    }
    /// Sets the fill identity (T-0209; 0 for non-fill events).
    /// @param v the fill ID
    /// @return this instance for chaining
    public MutableMatchingEvent fillId(final long v)               { this.fillId = v;                return this; }
    /// Marks the event as the refusal of a cancel or cancel/replace request (T-0219).
    /// @param commandType the refused request's command type wire value (0 for none)
    /// @param reason the refusal reason wire value (0 for none)
    /// @return this instance for chaining
    public MutableMatchingEvent refusal(final int commandType, final int reason) {
        this.refusedCommandType = commandType;
        this.refusalReason = reason;
        return this;
    }

    /// Sets the event's place in the matching cluster's output streams (T-0269).
    /// @param v `(shard + 1) << 48 | recordNumber`, or 0
    /// @return this instance for chaining
    public MutableMatchingEvent streamEventId(final long v)        { this.streamEventId = v;         return this; }

    /// Sets the incarnation of the matching shard's log that the event's record belongs to (T-0511).
    /// @param v the log incarnation, or 0
    /// @return this instance for chaining
    public MutableMatchingEvent logIncarnation(final long v)       { this.logIncarnation = v;        return this; }

    /// Marks the event as a fill made by the cancel/replace being applied (T-0387).
    /// @param v whether it is
    /// @return this instance for chaining
    public MutableMatchingEvent replaceFill(final boolean v)       { this.replaceFill = v;           return this; }

    /// Sets the instrument, side and account of the order an execution belongs to (T-0271).
    /// @param instrumentIdArg the instrument id
    /// @param sideArg the side wire value
    /// @param accountIdArg the account id
    /// @return this instance for chaining
    public MutableMatchingEvent attribution(final int instrumentIdArg, final int sideArg, final int accountIdArg) {
        this.instrumentId = instrumentIdArg;
        this.side = sideArg;
        this.accountId = accountIdArg;
        return this;
    }

    /// T-0522 (ADR 057, section 2): the session of the order the event belongs to.
    /// @param v the session, 0 for none
    /// @return this instance for chaining
    public MutableMatchingEvent sessionId(final int v) { this.sessionId = v; return this; }

    /// ADR 045: copies every field of `source` into this event.
    /// @param source the event to copy
    /// @return this instance for chaining
    public MutableMatchingEvent copyFrom(final MatchingEvent source) {
        this.eventType = source.eventType();
        this.orderId = source.orderId();
        this.execType = source.execType();
        this.fillPrice = source.fillPrice();
        this.fillQuantity = source.fillQuantity();
        this.leavesQuantity = source.leavesQuantity();
        this.cumulativeQuantity = source.cumulativeQuantity();
        this.eventSeqNo = source.eventSeqNo();
        this.receiptTimestampNs = source.receiptTimestampNs();
        this.executionTimestampNs = source.executionTimestampNs();
        // T-0606: the bytes, so that copying a fill allocates no String.
        this.clOrdId = "";
        this.clOrdIdLength = source.clOrdIdBytes(clOrdIdBytes);
        this.firmId = source.firmId();
        this.execInstFlags = source.execInstFlags();
        this.fillId = source.fillId();
        this.refusedCommandType = source.refusedCommandType();
        this.refusalReason = source.refusalReason();
        this.streamEventId = source.streamEventId();
        this.logIncarnation = source.logIncarnation();
        this.instrumentId = source.instrumentId();
        this.side = source.side();
        this.accountId = source.accountId();
        this.replaceFill = source.isReplaceFill();
        this.sessionId = source.sessionId();
        return this;
    }

    /// Resets all fields to zero / empty for object reuse.
    public void reset() {
        eventType = 0;
        orderId = 0;
        execType = 0;
        fillPrice = 0;
        fillQuantity = 0;
        leavesQuantity = 0;
        cumulativeQuantity = 0;
        eventSeqNo = 0;
        receiptTimestampNs = 0;
        executionTimestampNs = 0;
        clOrdId = "";
        clOrdIdLength = 0;
        firmId = 0;
        execInstFlags = 0;
        fillId = 0;
        refusedCommandType = 0;
        refusalReason = 0;
        streamEventId = 0;
        logIncarnation = 0;
        instrumentId = 0;
        side = 0;
        accountId = 0;
        replaceFill = false;
        sessionId = 0;
    }

    @Override
    public String toString() {
        return "MutableMatchingEvent{eventType=" + eventType
            + ", orderId=" + orderId
            + ", execType=" + execType
            + ", fillPrice=" + fillPrice
            + ", fillQuantity=" + fillQuantity
            + ", leavesQuantity=" + leavesQuantity + "}";
    }
}
