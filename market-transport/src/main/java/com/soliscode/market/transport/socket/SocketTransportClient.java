/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.socket;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;

import com.soliscode.market.api.Codec;

/// Establishes an outbound TCP connection and wraps it as a `SocketTransport`.
public final class SocketTransportClient {

    private SocketTransportClient() {}

    /// Connects to the remote endpoint and returns a SocketTransport.
    ///
    /// Throws `IOException` on connection failure (caller retries via Spring Retry).
    ///
    /// @param host the remote host
    /// @param port the remote port
    /// @param codec the codec to use for encoding/decoding
    /// @param maxFrameSize maximum wire frame size in bytes
    /// @param <C> command type
    /// @param <E> event type
    ///
    /// @return a connected SocketTransport
    /// @throws IOException if the connection cannot be established
    public static <C, E> SocketTransport<C, E> connect(
            final String host, final int port, final Codec<C, E> codec, final int maxFrameSize) throws IOException {
        SocketChannel channel = SocketChannel.open();
        channel.connect(new InetSocketAddress(host, port));
        return new SocketTransport<>(channel, codec, maxFrameSize);
    }
}
