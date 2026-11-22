/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.frame;

import java.nio.ByteBuffer;

/// Stateless utility for reading and writing length-prefixed frames over NIO byte buffers.
/// Used by `SocketTransport`.
///
/// Wire frame format:
/// ```
/// +---------------------+--------------------------+
/// | 4-byte length (BE)  | payload (encoded bytes)  |
/// +---------------------+--------------------------+
/// ```
/// Length field: big-endian `int32` containing the byte count of the payload
/// (excluding the 4-byte header itself).
///
///
/// Thread safety: stateless — all methods are safe for concurrent use.
public final class FrameCodec {

    /// Header size: 4-byte big-endian length prefix.
    public static final int HEADER_SIZE = 4;

    private FrameCodec() {}

    /// Writes the length header at position 0 of the buffer.
    ///
    /// @param buffer the buffer to write to (must have at least `.HEADER_SIZE` bytes)
    /// @param payloadSize the size of the payload in bytes (must be non-negative)
    public static void writeHeader(final ByteBuffer buffer, final int payloadSize) {
        buffer.putInt(0, payloadSize);
    }

    /// Reads the length header from the current position of the buffer.
    ///
    /// @param buffer the buffer positioned at the start of a frame header
    ///
    /// @return the payload size, or `-1` if insufficient data for the header
    public static int readHeader(final ByteBuffer buffer) {
        if (buffer.remaining() < HEADER_SIZE) {
            return -1;
        }
        return buffer.getInt();
    }

    /// Returns the total frame size (header + payload) for a given payload size.
    ///
    /// @param payloadSize the payload size in bytes
    ///
    /// @return total frame size in bytes
    public static int totalFrameSize(final int payloadSize) {
        return HEADER_SIZE + payloadSize;
    }
}
