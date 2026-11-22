/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.agrona.concurrent.UnsafeBuffer;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.builder.SessionHeaderEncoder;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/// Test helper for T-0133 Artio outbound-builder mirror tests. Encodes a
/// populated Artio `Encoder` into a scratch buffer and exposes the
/// resulting offset/length so test methods can hand the bytes back to a
/// matching `Decoder` for tag-level assertions — the same parity strategy
/// the inbound `ArtioFixTranslator` mirror tests use (see
/// [ArtioFixTranslatorTestSupport]).
///
/// Buffer is sized at 4 KiB which is well above the maximum framed FIX
/// `ExecutionReport` envelope produced by the tests (longest scenario is
/// ~250 bytes).
final class ArtioOutboundTestSupport {

    private static final int BUFFER_CAPACITY = 64 * 1024;

    private ArtioOutboundTestSupport() { }

    /// Encodes the supplied encoder into a fresh scratch buffer. The
    /// encoder's header is first populated with stub values for the
    /// session-managed fields (BeginString, SenderCompID, TargetCompID,
    /// MsgSeqNum, SendingTime). Production Artio sessions populate
    /// these via `Session.send`, but unit tests must set them inline so
    /// `CODEC_VALIDATION_ENABLED` doesn't reject the encode.
    ///
    /// @param encoder the populated encoder
    /// @return the encoded frame (buffer + offset + length)
    static EncodedFrame encode(final Encoder encoder) {
        SessionHeaderEncoder header = encoder.header();
        header.beginString("FIX.4.4");
        header.senderCompID("MARKET");
        header.targetCompID("CLIENT");
        header.msgSeqNum(1);
        header.sendingTime("20260101-00:00:00.000".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[BUFFER_CAPACITY]);
        MutableAsciiBuffer ascii = new MutableAsciiBuffer(buffer);
        long result = encoder.encode(ascii, 0);
        int offset = Encoder.offset(result);
        int length = Encoder.length(result);
        return new EncodedFrame(buffer, ascii, offset, length);
    }

    /// Encoded message frame: backing buffer plus the start/length of
    /// the encoded bytes.
    ///
    /// @param buffer the wrapped buffer
    /// @param ascii  the `MutableAsciiBuffer` view of `buffer`
    /// @param offset start offset of the encoded message
    /// @param length length in bytes of the encoded message
    record EncodedFrame(UnsafeBuffer buffer, MutableAsciiBuffer ascii, int offset, int length) {
        /// Returns the bytes as a US-ASCII string (test-debug helper).
        @Override
        public String toString() {
            byte[] copy = new byte[length];
            buffer.getBytes(offset, copy);
            return new String(copy);
        }
    }
}
