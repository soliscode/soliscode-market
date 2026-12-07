/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.codec.sbe.generated.MatchingCommandDecoder;
import com.soliscode.market.transport.codec.sbe.generated.MatchingCommandEncoder;
import com.soliscode.market.transport.codec.sbe.generated.MatchingEventDecoder;
import com.soliscode.market.transport.codec.sbe.generated.MatchingEventEncoder;

/// Zero-allocation SBE codec for `MatchingCommand` / `MatchingEvent`.
///
/// Wraps Agrona `UnsafeBuffer` internally while accepting
/// [java.nio.ByteBuffer] at the `Codec` interface boundary.
///
/// Thread safety: NOT thread-safe. One instance per thread.
public class SbeCodec implements Codec<MatchingCommand, MatchingEvent> {

    // Pre-allocated encoders/decoders — no per-call allocation
    private final MatchingCommandEncoder commandEncoder = new MatchingCommandEncoder();
    private final MatchingCommandDecoder commandDecoder = new MatchingCommandDecoder();
    private final MatchingEventEncoder   eventEncoder   = new MatchingEventEncoder();
    private final MatchingEventDecoder   eventDecoder   = new MatchingEventDecoder();

    /// Flyweight wrappers implementing market-api interfaces
    private final FlyweightMatchingCommand flyweightCommand = new FlyweightMatchingCommand();
    private final FlyweightMatchingEvent   flyweightEvent   = new FlyweightMatchingEvent();

    /// Internal Agrona buffer wrapping the caller's ByteBuffer — no allocation
    private final UnsafeBuffer wrapBuffer = new UnsafeBuffer();

    /// Reusable byte array for clOrdId encoding
    private final byte[] clOrdIdBytes = new byte[64];

    /// Creates a new SBE codec with pre-allocated encoders and decoders.
    public SbeCodec() {}

    @Override
    public int encode(final MatchingCommand command, final ByteBuffer buffer, final int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.capacity() - offset);
        commandEncoder.wrap(wrapBuffer, 0);
        commandEncoder.commandType((short) command.commandType());
        // T-0522 (ADR 057, section 2): the 32-bit session in its own field; the 16-bit one too when it
        // fits (outside a matching cluster), so that the old field never holds a cut session.
        int session = command.sessionId();
        commandEncoder.fullSession(session);
        commandEncoder.sessionId(session >= 0 && session <= 0xFFFF ? session : 0);
        commandEncoder.instrumentId(command.instrumentId());
        commandEncoder.orderId(command.orderId());
        commandEncoder.side((short) command.side());
        commandEncoder.orderType((short) command.orderType());
        commandEncoder.accountId(command.accountId());
        commandEncoder.firmId(command.firmId());
        commandEncoder.price(command.price());
        commandEncoder.stopPrice(command.stopPrice());
        commandEncoder.quantity(command.quantity());
        commandEncoder.displayQuantity(command.displayQuantity());
        commandEncoder.minQuantity(command.minQuantity());
        commandEncoder.receiptTimestampNs(command.receiptTimestampNs());
        encodeClOrdId(command.clOrdId(), commandEncoder);
        commandEncoder.pegType((short) (command.pegType() & 0xFF));
        commandEncoder.pegOffset(command.pegOffset());
        commandEncoder.pegLimitPrice(command.pegLimitPrice());
        commandEncoder.execInstFlags((short) (command.execInstFlags() & 0xFF));
        commandEncoder.timeInForce((short) (command.timeInForce() & 0xFF)); // T-0278
        commandEncoder.participantId(command.participantId());
        return commandEncoder.encodedLength();
    }

    @Override
    public MatchingEvent decode(final ByteBuffer buffer, final int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.capacity() - offset);
        eventDecoder.wrap(wrapBuffer, 0, MatchingEventDecoder.BLOCK_LENGTH, MatchingEventDecoder.SCHEMA_VERSION);
        flyweightEvent.wrap(eventDecoder);
        // Valid until next decode() call
        return flyweightEvent;
    }

    @Override
    public int encodeEvent(final MatchingEvent event, final ByteBuffer buffer, final int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.capacity() - offset);
        eventEncoder.wrap(wrapBuffer, 0);
        eventEncoder.eventType((short) event.eventType());
        eventEncoder.orderId(event.orderId());
        eventEncoder.execType((short) event.execType());
        eventEncoder.fillPrice(event.fillPrice());
        eventEncoder.fillQuantity(event.fillQuantity());
        eventEncoder.leavesQuantity(event.leavesQuantity());
        eventEncoder.cumulativeQuantity(event.cumulativeQuantity());
        eventEncoder.eventSeqNo(event.eventSeqNo());
        eventEncoder.receiptTimestampNs(event.receiptTimestampNs());
        eventEncoder.executionTimestampNs(event.executionTimestampNs());
        encodeClOrdIdEvent(event, eventEncoder);
        eventEncoder.fillId(event.fillId()); // T-0209
        eventEncoder.refusedCommandType((short) event.refusedCommandType()); // T-0219
        eventEncoder.refusalReason((short) event.refusalReason());
        eventEncoder.instrumentId(event.instrumentId()); // T-0271
        eventEncoder.accountId(event.accountId());
        eventEncoder.side((short) event.side());
        eventEncoder.replaceFill((short) (event.isReplaceFill() ? 1 : 0)); // T-0387
        eventEncoder.sessionId(event.sessionId()); // T-0522
        eventEncoder.firmId(event.firmId()); // T-0606
        eventEncoder.execInstFlags((short) event.execInstFlags());
        return eventEncoder.encodedLength();
    }

    @Override
    public MatchingCommand decodeCommand(final ByteBuffer buffer, final int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.capacity() - offset);
        commandDecoder.wrap(wrapBuffer, 0, MatchingCommandDecoder.BLOCK_LENGTH, MatchingCommandDecoder.SCHEMA_VERSION);
        flyweightCommand.wrap(commandDecoder);
        // Valid until next decodeCommand() call
        return flyweightCommand;
    }

    // --- Private helpers ---

    private void encodeClOrdId(final String clOrdId, final MatchingCommandEncoder encoder) {
        Arrays.fill(clOrdIdBytes, (byte) 0);
        if (clOrdId != null && !clOrdId.isEmpty()) {
            byte[] src = clOrdId.getBytes(StandardCharsets.US_ASCII);
            int len = Math.min(src.length, 64);
            System.arraycopy(src, 0, clOrdIdBytes, 0, len);
        }
        for (int i = 0; i < 64; i++) {
            encoder.clOrdId(i, (byte) clOrdIdBytes[i]);
        }
    }

    /// T-0606: from the event's bytes, so that encoding a fill allocates nothing.
    private void encodeClOrdIdEvent(final MatchingEvent event, final MatchingEventEncoder encoder) {
        Arrays.fill(clOrdIdBytes, (byte) 0);
        event.clOrdIdBytes(clOrdIdBytes);
        for (int i = 0; i < 64; i++) {
            encoder.clOrdId(i, (byte) clOrdIdBytes[i]);
        }
    }
}
