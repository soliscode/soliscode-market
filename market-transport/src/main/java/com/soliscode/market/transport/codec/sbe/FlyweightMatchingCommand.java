/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.transport.codec.sbe.generated.MatchingCommandDecoder;

/// Zero-allocation flyweight implementation of `MatchingCommand` backed by
/// the SBE-generated `MatchingCommandDecoder`.
///
/// Valid only until the next `decode` / `decodeCommand` call on the
/// owning `SbeCodec` instance. Callers that need to retain data must copy
/// fields into a `MutableMatchingCommand`.
///
/// Thread safety: NOT thread-safe.
public class FlyweightMatchingCommand implements MatchingCommand {

    @SuppressWarnings("NullAway.Init") // set by wrap() before first access; flyweight contract enforced by SbeCodec
    private MatchingCommandDecoder decoder;

    /// Creates a new flyweight. Must be initialized via `wrap()` before use.
    public FlyweightMatchingCommand() {}

    /// Wraps this flyweight around the given decoder. Called by SbeCodec only.
    void wrap(final MatchingCommandDecoder decoderArg) {
        this.decoder = decoderArg;
    }

    @Override public int commandType()         { return decoder.commandType(); }
    /// T-0522 (ADR 057, section 2): the 32-bit session, or the 16-bit field of an entry written
    /// before it (whose new field reads 0).
    @Override public int sessionId() {
        int session = decoder.fullSession();
        return session != 0 ? session : decoder.sessionId();
    }
    @Override public int instrumentId()        { return decoder.instrumentId(); }
    @Override public long orderId()            { return decoder.orderId(); }
    @Override public int side()                { return decoder.side(); }
    @Override public int orderType()           { return decoder.orderType(); }
    @Override public int accountId()           { return decoder.accountId(); }
    @Override public int firmId()              { return decoder.firmId(); }
    @Override public int execInstFlags()       { return decoder.execInstFlags(); }
    @Override public int timeInForce()         { return decoder.timeInForce(); } // T-0278
    @Override public int participantId()       { return decoder.participantId(); }
    @Override public long price()              { return decoder.price(); }
    @Override public long stopPrice()          { return decoder.stopPrice(); }
    @Override public long quantity()           { return decoder.quantity(); }
    @Override public long displayQuantity()    { return decoder.displayQuantity(); }
    @Override public long minQuantity()        { return decoder.minQuantity(); }
    @Override public long receiptTimestampNs() { return decoder.receiptTimestampNs(); }
    @Override public byte pegType()            { return (byte) decoder.pegType(); }
    @Override public int pegOffset()           { return decoder.pegOffset(); }
    @Override public long pegLimitPrice()      { return decoder.pegLimitPrice(); }

    @Override
    public int clOrdIdBytes(final byte[] dst) {
        // T-0606 (ADR 064): the bytes as they are, with no String (the engine keeps them with the order).
        int n = Math.min(MatchingCommandDecoder.clOrdIdLength(), dst.length);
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
        // SBE char array: trim null padding to get the actual string
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < MatchingCommandDecoder.clOrdIdLength(); i++) {
            char c = (char) decoder.clOrdId(i);
            if (c == '\0') {
                break;
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
