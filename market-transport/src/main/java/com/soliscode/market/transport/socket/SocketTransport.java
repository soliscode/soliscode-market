/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.socket;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Codec;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.frame.FrameCodec;

/// NIO TCP transport with length-prefixed binary frames.
///
/// Delegates encoding/decoding to a configured `Codec`. Supports both
/// `SbeCodec` (production) and `TextCodec` (debugging).
///
/// Thread safety: single-threaded per direction. Send and receive may run on
/// different threads, but each direction is single-threaded.
///
/// @param <C> command type
/// @param <E> event type
public class SocketTransport<C, E> implements Transport<C, E> {

    private final SocketChannel channel;
    private final Codec<C, E> codec;
    private final ByteBuffer sendBuffer;
    private final ByteBuffer recvBuffer;
    private volatile boolean closed;

    /// Creates a socket transport wrapping the given channel.
    ///
    /// @param channelArg the NIO socket channel
    /// @param codecArg the codec for encoding/decoding frames
    /// @param maxFrameSize the maximum payload size in bytes
    public SocketTransport(final SocketChannel channelArg, final Codec<C, E> codecArg, final int maxFrameSize) {
        this.channel = channelArg;
        this.codec = codecArg;
        this.sendBuffer = ByteBuffer.allocateDirect(maxFrameSize + FrameCodec.HEADER_SIZE);
        this.recvBuffer = ByteBuffer.allocateDirect(maxFrameSize + FrameCodec.HEADER_SIZE);
    }

    @Override
    public boolean send(final C command) {
        if (closed) {
            return false;
        }
        try {
            sendBuffer.clear();
            // Reserve header space
            sendBuffer.position(FrameCodec.HEADER_SIZE);
            int payloadBytes = codec.encode(command, sendBuffer, FrameCodec.HEADER_SIZE);
            FrameCodec.writeHeader(sendBuffer, payloadBytes);
            sendBuffer.limit(FrameCodec.HEADER_SIZE + payloadBytes);
            sendBuffer.position(0);
            while (sendBuffer.hasRemaining()) {
                channel.write(sendBuffer);
            }
            return true;
        } catch (final IOException e) {
            closed = true;
            return false;
        }
    }

    @Override
    public @Nullable E poll() {
        if (closed) {
            return null;
        }
        try {
            recvBuffer.clear();
            recvBuffer.limit(FrameCodec.HEADER_SIZE);
            int read = channel.read(recvBuffer);
            if (read < FrameCodec.HEADER_SIZE) {
                return null;
            }
            recvBuffer.flip();
            int payloadSize = FrameCodec.readHeader(recvBuffer);
            if (payloadSize <= 0) {
                return null;
            }
            recvBuffer.clear();
            recvBuffer.limit(payloadSize);
            channel.read(recvBuffer);
            recvBuffer.flip();
            return codec.decode(recvBuffer, 0);
        } catch (final IOException e) {
            closed = true;
            return null;
        }
    }

    @Override
    public int drain(final Consumer<E> handler, final int limit) {
        int count = 0;
        E event;
        while (count < limit && (event = poll())
            != null) {
            handler.accept(event);
            count++;
        }
        return count;
    }

    @Override
    public void close() {
        closed = true;
        try {
            channel.close();
        } catch (final IOException ignored) {
            // intentionally empty — best-effort close on shutdown
        }
    }

    /// Returns true if the transport has been closed.
    ///
    /// @return true if closed
    public boolean isClosed() {
        return closed;
    }
}
