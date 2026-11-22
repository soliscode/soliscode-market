/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session.fixp;

import java.nio.ByteOrder;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

import com.soliscode.market.session.fixp.sbe.session.generated.MessageHeaderDecoder;

/// The Simple Open Framing Header that starts every FIXP frame (Feature 042 FXS-2, design §2): a
/// `uint32` message length, which counts the header, and a `uint16` encoding type, both big-endian.
/// The venue takes one encoding type, SBE 1.0 little-endian (`0xEB50`, so `EB 50` on the wire).
///
/// A frame is valid when its encoding type is SBE 1.0 little-endian and its length is at least
/// [#MIN_FRAME_LENGTH] (the header and an SBE message header) and at most the configured maximum
/// frame. Anything else ends the connection without a reply.
///
/// Thread safety: stateless.
public final class Sofh {

    /// The header's length: the message length and the encoding type.
    public static final int HEADER_LENGTH = 6;

    /// The encoding type of SBE 1.0 little-endian.
    public static final int SBE_LITTLE_ENDIAN = 0xEB50;

    /// The shortest valid frame: the header and an SBE message header.
    public static final int MIN_FRAME_LENGTH = HEADER_LENGTH + MessageHeaderDecoder.ENCODED_LENGTH;

    /// [#frameLength] of bytes that do not yet hold a whole frame.
    public static final int INCOMPLETE = 0;

    /// [#frameLength] of a frame that is not valid.
    public static final int INVALID = -1;

    private static final int ENCODING_TYPE_OFFSET = 4;
    private static final long UINT32_MASK = 0xFFFF_FFFFL;
    private static final int UINT16_MASK = 0xFFFF;

    private Sofh() {
    }

    /// Returns the length of the frame that starts at `offset`, header included, once all of it is
    /// there. The header is checked as soon as it has arrived, so an invalid frame is known before
    /// its body.
    ///
    /// @param buffer the bytes received
    /// @param offset where the frame starts
    /// @param available how many bytes from `offset` have been received
    /// @param maxFrameLength the longest frame taken, at least [#MIN_FRAME_LENGTH]
    /// @return the frame's length; [#INCOMPLETE] if more bytes are needed; [#INVALID] if the frame is
    ///     not valid
    public static int frameLength(final DirectBuffer buffer, final int offset, final int available,
            final int maxFrameLength) {
        if (available < HEADER_LENGTH) {
            return INCOMPLETE;
        }
        long length = buffer.getInt(offset, ByteOrder.BIG_ENDIAN) & UINT32_MASK;
        int encodingType = buffer.getShort(offset + ENCODING_TYPE_OFFSET, ByteOrder.BIG_ENDIAN) & UINT16_MASK;
        if (encodingType != SBE_LITTLE_ENDIAN || length < MIN_FRAME_LENGTH || length > maxFrameLength) {
            return INVALID;
        }
        return available < length ? INCOMPLETE : (int) length;
    }

    /// Writes a header for an SBE 1.0 little-endian frame.
    ///
    /// @param buffer where the frame is written
    /// @param offset where the frame starts
    /// @param frameLength the frame's length, header included
    public static void write(final MutableDirectBuffer buffer, final int offset, final int frameLength) {
        buffer.putInt(offset, frameLength, ByteOrder.BIG_ENDIAN);
        buffer.putShort(offset + ENCODING_TYPE_OFFSET, (short) SBE_LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN);
    }
}
