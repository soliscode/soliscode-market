/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.socket;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.function.Consumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Codec;

/// NIO-based TCP server that accepts inbound connections and creates
/// `SocketTransport` instances for each accepted connection.
///
/// @param <C> command type
/// @param <E> event type
public class SocketTransportServer<C, E> {

    private final String bindHost;
    private final int bindPort;
    private final Codec<C, E> codec;
    private final int maxFrameSize;
    private @Nullable ServerSocketChannel serverChannel;
    private @Nullable Consumer<SocketTransport<C, E>> connectionHandler;
    private volatile boolean running;

    /// Creates a socket transport server.
    ///
    /// @param bindHostArg the host address to bind to
    /// @param bindPortArg the port to bind to
    /// @param codecArg the codec for encoding/decoding frames
    /// @param maxFrameSizeArg the maximum payload size in bytes
    public SocketTransportServer(final String bindHostArg, final int bindPortArg, final Codec<C, E> codecArg,
                                 final int maxFrameSizeArg) {
        this.bindHost = bindHostArg;
        this.bindPort = bindPortArg;
        this.codec = codecArg;
        this.maxFrameSize = maxFrameSizeArg;
    }

    /// Registers a handler invoked when a new connection is accepted.
    ///
    /// @param handler the connection handler
    public void onConnection(final Consumer<SocketTransport<C, E>> handler) {
        this.connectionHandler = handler;
    }

    /// Starts the NIO acceptor loop on a dedicated daemon thread.
    ///
    /// @throws IOException if the server socket cannot be opened or bound
    public void start() throws IOException {
        ServerSocketChannel server = ServerSocketChannel.open();
        serverChannel = server;
        server.bind(new InetSocketAddress(bindHost, bindPort));
        server.configureBlocking(true);
        running = true;
        Thread acceptThread = new Thread(() -> acceptLoop(server), "socket-transport-acceptor");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /// The port the server listens on: the one bound, or the one chosen for a bind to port 0.
    ///
    /// @return the local port, or -1 before [#start]
    /// @throws IOException if the server socket's address cannot be read, as after [#close]
    ///     (a `ClosedChannelException`)
    public int localPort() throws IOException {
        ServerSocketChannel server = serverChannel;
        return server == null ? -1 : ((InetSocketAddress) server.getLocalAddress()).getPort();
    }

    private void acceptLoop(final ServerSocketChannel server) {
        while (running) {
            try {
                SocketChannel client = server.accept();
                Consumer<SocketTransport<C, E>> handler = connectionHandler;
                if (client != null && handler != null) {
                    handler.accept(new SocketTransport<>(client, codec, maxFrameSize));
                }
            } catch (final IOException e) {
                // a failed accept is retried while running; close() ends the loop this way
            }
        }
    }

    /// Stops accepting new connections and closes the server socket.
    public void close() {
        running = false;
        try {
            if (serverChannel != null) {
                serverChannel.close();
            }
        } catch (final IOException ignored) {
            // intentionally empty
        }
    }
}
