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
        serverChannel = ServerSocketChannel.open();
        serverChannel.bind(new InetSocketAddress(bindHost, bindPort));
        serverChannel.configureBlocking(true);
        running = true;
        Thread acceptThread = new Thread(this::acceptLoop, "socket-transport-acceptor");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        ServerSocketChannel server = serverChannel;
        if (server == null) {
            return;
        }
        while (running) {
            try {
                SocketChannel client = server.accept();
                Consumer<SocketTransport<C, E>> handler = connectionHandler;
                if (client != null && handler != null) {
                    handler.accept(new SocketTransport<>(client, codec, maxFrameSize));
                }
            } catch (final IOException e) {
                if (running) {
                    // log error
                }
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
