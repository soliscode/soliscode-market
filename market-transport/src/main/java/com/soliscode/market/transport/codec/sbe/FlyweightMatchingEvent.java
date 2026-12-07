/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.codec.sbe.generated.MatchingEventDecoder;

/// Zero-allocation flyweight implementation of `MatchingEvent` backed by
/// the SBE-generated `MatchingEventDecoder`.
///
/// Thread safety: NOT thread-safe.
public class FlyweightMatchingEvent implements MatchingEvent {

    @SuppressWarnings("NullAway.Init") // set by wrap() before first access; flyweight contract enforced by SbeCodec
    private MatchingEventDecoder decoder;

    /// Creates a new flyweight. Must be initialized via `wrap()` before use.
    public FlyweightMatchingEvent() {}

    void wrap(final MatchingEventDecoder decoderArg) {
        this.decoder = decoderArg;
    }

    @Override public int eventType()             { return decoder.eventType(); }
    @Override public long orderId()              { return decoder.orderId(); }
    @Override public int execType()              { return decoder.execType(); }
    @Override public long fillPrice()            { return decoder.fillPrice(); }
    @Override public long fillQuantity()         { return decoder.fillQuantity(); }
    @Override public long leavesQuantity()       { return decoder.leavesQuantity(); }
    @Override public long cumulativeQuantity()   { return decoder.cumulativeQuantity(); }
    @Override public long eventSeqNo()           { return decoder.eventSeqNo(); }
    @Override public long receiptTimestampNs()   { return decoder.receiptTimestampNs(); }
    @Override public long executionTimestampNs() { return decoder.executionTimestampNs(); }
    @Override public long fillId()               { return decoder.fillId(); }

    // T-0219: a record older than schema version 4 decodes these as the null value (255).
    @Override
    public int refusedCommandType() {
        short v = decoder.refusedCommandType();
        return v == MatchingEventDecoder.refusedCommandTypeNullValue() ? 0 : v;
    }

    @Override
    public int instrumentId() {
        int v = decoder.instrumentId();
        return v == MatchingEventDecoder.instrumentIdNullValue() ? 0 : v;
    }

    @Override
    public int accountId() {
        int v = decoder.accountId();
        return v == MatchingEventDecoder.accountIdNullValue() ? 0 : v;
    }

    /// T-0522 (ADR 057, section 2): the session of the order the event belongs to.
    @Override
    public int sessionId() {
        int v = decoder.sessionId();
        return v == MatchingEventDecoder.sessionIdNullValue() ? 0 : v;
    }

    @Override
    public boolean isReplaceFill() {
        short v = decoder.replaceFill();
        return v == 1;
    }

    @Override
    public int side() {
        short v = decoder.side();
        return v == MatchingEventDecoder.sideNullValue() ? 0 : v;
    }

    @Override
    public int refusalReason() {
        short v = decoder.refusalReason();
        return v == MatchingEventDecoder.refusalReasonNullValue() ? 0 : v;
    }

    /// T-0606 (ADR 064): a fill's order's firm.
    @Override
    public int firmId() {
        int v = decoder.firmId();
        return v == MatchingEventDecoder.firmIdNullValue() ? 0 : v;
    }

    /// T-0606 (ADR 064): a fill's order's `ExecInst` flags.
    @Override
    public int execInstFlags() {
        short v = decoder.execInstFlags();
        return v == MatchingEventDecoder.execInstFlagsNullValue() ? 0 : v;
    }

    /// T-0606: the `ClOrdID`'s bytes, without a `String`.
    @Override
    public int clOrdIdBytes(final byte[] dst) {
        int n = Math.min(MatchingEventDecoder.clOrdIdLength(), dst.length);
        for (int i = 0; i < n; i++) {
            byte b = decoder.clOrdId(i);
            if (b == 0) {
                return i;
            }
            dst[i] = b;
        }
        return n;
    }

    @Override
    public String clOrdId() {
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < MatchingEventDecoder.clOrdIdLength(); i++) {
            char c = (char) decoder.clOrdId(i);
            if (c == '\0') {
                break;
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
