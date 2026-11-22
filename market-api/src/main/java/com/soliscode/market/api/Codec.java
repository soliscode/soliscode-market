/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.api;

import java.nio.ByteBuffer;

/// Encodes commands and decodes events for wire transmission.
///
/// Two implementations are provided: `SbeCodec` (zero-copy binary,
/// production default) and `TextCodec` (human-readable key=value, debugging).
/// In Topology A (in-process), no codec is used -- objects are passed by reference.
///
/// Thread safety: a single `Codec` instance is not thread-safe.
/// Each thread that encodes or decodes must own its own instance (or use
/// thread-local instances). Implementations pre-allocate internal buffers
/// at construction time.
///
/// @param <C> the command type
/// @param <E> the event type
public interface Codec<C, E> {

    /// Encodes a command into the given buffer starting at the specified offset.
    ///
    /// The caller provides a pre-allocated buffer. The codec writes into it
    /// without allocating heap memory. Returns the number of bytes written.
    ///
    /// @param command the command to encode; must not be null
    /// @param buffer the target buffer; must have sufficient remaining capacity
    /// @param offset the byte offset within the buffer to begin writing
    ///
    /// @return the number of bytes written
    int encode(C command, ByteBuffer buffer, int offset);

    /// Decodes an event from the given buffer starting at the specified offset.
    ///
    /// For zero-copy codecs (SBE), the returned object may be a flyweight
    /// backed by the buffer -- it is valid only until the next decode call
    /// or until the buffer is reused. Callers that need to retain the data
    /// must copy it before the next decode.
    ///
    /// @param buffer the source buffer containing encoded data
    /// @param offset the byte offset within the buffer to begin reading
    ///
    /// @return the decoded event
    /// @throws IllegalArgumentException if the buffer contains malformed data
    E decode(ByteBuffer buffer, int offset);

    /// Encodes an event (reverse direction) into the given buffer.
    ///
    /// Used by the consumer side to send events back to the producer.
    ///
    /// @param event the event to encode; must not be null
    /// @param buffer the target buffer
    /// @param offset the byte offset within the buffer
    ///
    /// @return the number of bytes written
    int encodeEvent(E event, ByteBuffer buffer, int offset);

    /// Decodes a command (reverse direction) from the given buffer.
    ///
    /// Used by the consumer side to read inbound commands.
    ///
    /// @param buffer the source buffer
    /// @param offset the byte offset within the buffer
    ///
    /// @return the decoded command
    /// @throws IllegalArgumentException if the buffer contains malformed data
    C decodeCommand(ByteBuffer buffer, int offset);
}
