/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.codec.sbe;

import java.nio.ByteBuffer;

import org.agrona.concurrent.UnsafeBuffer;

import com.soliscode.market.api.BookDelta;
import com.soliscode.market.transport.codec.sbe.generated.BookDeltaDecoder;
import com.soliscode.market.transport.codec.sbe.generated.BookDeltaEncoder;
import com.soliscode.market.transport.codec.sbe.generated.MessageHeaderDecoder;
import com.soliscode.market.transport.codec.sbe.generated.MessageHeaderEncoder;

/// SBE codec for `BookDelta` (Feature 026, template ID 10).
///
/// Wraps the generated `BookDeltaEncoder` / `BookDeltaDecoder` into a
/// domain-interface façade that accepts `java.nio.ByteBuffer` at its
/// boundary, matching the shape of the existing `SbeCodec` for
/// `MatchingCommand` / `MatchingEvent`.
///
/// `BookDelta` is a one-directional event (matching → market-data), so this
/// codec does not implement the bidirectional `Codec<C, E>` interface —
/// it exposes only `encode(BookDelta, ByteBuffer, int)` and
/// `decode(ByteBuffer, int)`.
///
/// Thread safety: NOT thread-safe. One instance per thread.
public final class BookDeltaCodec {

    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final BookDeltaEncoder encoder = new BookDeltaEncoder();
    private final BookDeltaDecoder decoder = new BookDeltaDecoder();
    private final FlyweightBookDelta flyweight;
    private final UnsafeBuffer wrapBuffer = new UnsafeBuffer();

    /// Creates a codec sized for up to `maxEntries` per-level entries per
    /// message. Allocates the decode-side flyweight's internal arrays at
    /// construction; no per-call heap allocation.
    ///
    /// @param maxEntries maximum entries per `BookDelta` (typically
    ///        `market.market-data.incremental.max-delta-entries`)
    public BookDeltaCodec(final int maxEntries) {
        this.flyweight = new FlyweightBookDelta(maxEntries);
    }

    /// Encodes a `BookDelta` into the given buffer starting at `offset`.
    /// Writes the standard SBE message header followed by the block-length
    /// fields and the `entries` repeating group.
    ///
    /// @param delta the event to encode
    /// @param buffer target buffer; must have sufficient remaining capacity
    /// @param offset byte offset within the buffer
    /// @return total bytes written, including the message header
    public int encode(final BookDelta delta, final ByteBuffer buffer, final int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.capacity() - offset);
        encoder.wrapAndApplyHeader(wrapBuffer, 0, headerEncoder);
        encoder.instrumentId(delta.instrumentId());
        encoder.sequenceNumber(delta.sequenceNumber());

        int n = delta.entryCount();
        BookDeltaEncoder.EntriesEncoder entries = encoder.entriesCount(n);
        for (int i = 0; i < n; i++) {
            entries.next()
                    .side((short) delta.side(i))
                    .updateAction((short) delta.updateAction(i))
                    .price(delta.price(i))
                    .quantity(delta.quantity(i))
                    .orderCount(delta.orderCount(i));
        }
        return MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength();
    }

    /// Decodes a `BookDelta` from the given buffer starting at `offset`.
    /// Reads the message header to pick up the schema's block length and
    /// version, then returns a flyweight backed by buffered entries.
    ///
    /// The returned reference is valid only until the next `decode()` call
    /// on this codec instance; callers that need to retain the data must
    /// copy it.
    ///
    /// @param buffer source buffer
    /// @param offset byte offset within the buffer
    /// @return the decoded `BookDelta` (flyweight, not thread-safe)
    /// @throws IllegalArgumentException if the buffer does not carry a
    ///         `BookDelta` message (wrong template ID)
    public BookDelta decode(final ByteBuffer buffer, final int offset) {
        wrapBuffer.wrap(buffer, offset, buffer.capacity() - offset);
        headerDecoder.wrap(wrapBuffer, 0);
        if (headerDecoder.templateId() != BookDeltaDecoder.TEMPLATE_ID) {
            throw new IllegalArgumentException(
                    "Expected BookDelta templateId="
                            + BookDeltaDecoder.TEMPLATE_ID
                            + " but got " + headerDecoder.templateId());
        }
        decoder.wrap(wrapBuffer, MessageHeaderDecoder.ENCODED_LENGTH,
                headerDecoder.blockLength(), headerDecoder.version());
        flyweight.wrap(decoder);
        return flyweight;
    }
}
