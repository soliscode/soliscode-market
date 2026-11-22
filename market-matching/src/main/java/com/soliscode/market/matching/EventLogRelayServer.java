/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.CopyOnWriteArrayList;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptTailer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.PollIdle;

/// TCP relay server that streams matching-layer event log entries to
/// remote consumers (session layer, audit consumer) in Topology C.
///
/// Each accepted connection receives a dedicated daemon thread that
/// tails the Chronicle Queue event log from a client-specified start
/// position and streams length-prefixed raw entries over TCP.
///
/// The server is stateless: no consumer state is tracked. Multiple
/// concurrent consumers at different positions are supported, each
/// with its own Chronicle Queue tailer.
///
/// Wire format per streamed event:
/// ```
/// +---------------------+------------------------------------+
/// | 4-byte length (BE)  | Raw Chronicle Queue entry bytes    |
/// +---------------------+------------------------------------+
/// ```
///
/// Thread safety: `start()` and `stop()` are called from the
/// application lifecycle thread. Per-connection threads are
/// independent.
public final class EventLogRelayServer {

    private static final Logger LOG =
            LoggerFactory.getLogger(EventLogRelayServer.class);

    /// Handshake size: 4-byte shardId + 8-byte startPosition.
    private static final int HANDSHAKE_SIZE = 12;

    /// Header size for length-prefixed frames.
    private static final int FRAME_HEADER_SIZE = 4;

    /// Maximum raw entry size (256 KB — generous upper bound).
    private static final int MAX_ENTRY_SIZE = 256 * 1024;

    /// Spin-wait pause duration in nanoseconds when tailer has no data.
    private static final int SPIN_WAIT_ITERATIONS = 64;

    private final int port;
    private final ChronicleQueue eventLogQueue;
    private final RelayAddressPublisher addressPublisher;
    private final CopyOnWriteArrayList<Thread> connectionThreads =
            new CopyOnWriteArrayList<>();

    private volatile @Nullable ServerSocketChannel serverChannel;
    private volatile @Nullable Thread acceptorThread;
    private volatile boolean running;

    /// Creates an event log relay server.
    ///
    /// @param portArg TCP port to bind on
    /// @param eventLogQueueArg the Chronicle Queue from `EventLogWriter`
    /// @param addressPublisherArg callback to publish the relay address
    ///        to etcd after binding
    public EventLogRelayServer(
            final int portArg,
            final ChronicleQueue eventLogQueueArg,
            final RelayAddressPublisher addressPublisherArg) {
        this.port = portArg;
        this.eventLogQueue = eventLogQueueArg;
        this.addressPublisher = addressPublisherArg;
    }

    /// Binds the server socket and starts the acceptor thread.
    ///
    /// After binding, publishes the relay address via the
    /// `RelayAddressPublisher` callback.
    ///
    /// @throws IOException if the server socket cannot be opened or
    ///         bound
    public void start() throws IOException {
        ServerSocketChannel ch = ServerSocketChannel.open();
        ch.configureBlocking(true);
        ch.bind(new InetSocketAddress(port));
        serverChannel = ch;

        int boundPort =
                ((InetSocketAddress) ch.getLocalAddress()).getPort();
        String host = InetAddress.getLocalHost().getHostAddress();
        running = true;

        Thread thread = new Thread(
                this::acceptLoop, "event-log-relay-acceptor");
        thread.setDaemon(true);
        thread.start();
        acceptorThread = thread;

        try {
            addressPublisher.publish(host, boundPort);
        } catch (final Exception e) {
            LOG.warn("Failed to publish relay address: {}",
                    e.getMessage());
        }

        LOG.info("Event log relay server started on port {}",
                boundPort);
    }

    /// Stops the server: closes the server socket and interrupts all
    /// connection threads.
    public void stop() {
        running = false;
        ServerSocketChannel ch = serverChannel;
        if (ch != null) {
            try {
                ch.close();
            } catch (final IOException ignored) {
                // best-effort close
            }
        }
        Thread at = acceptorThread;
        if (at != null) {
            at.interrupt();
        }
        for (final Thread t : connectionThreads) {
            t.interrupt();
        }
        connectionThreads.clear();
        LOG.info("Event log relay server stopped");
    }

    private void acceptLoop() {
        ServerSocketChannel server = serverChannel;
        if (server == null) {
            return;
        }
        while (running) {
            try {
                SocketChannel client = server.accept();
                if (client != null) {
                    String clientAddr =
                            client.getRemoteAddress().toString();
                    Thread connThread = new Thread(
                            () -> handleConnection(client),
                            "event-log-relay-" + clientAddr);
                    connThread.setDaemon(true);
                    connectionThreads.add(connThread);
                    connThread.start();
                }
            } catch (final IOException e) {
                if (running) {
                    LOG.warn("Accept failed: {}", e.getMessage());
                }
            }
        }
    }

    private void handleConnection(final SocketChannel client) {
        String clientAddr = "unknown";
        try {
            clientAddr = client.getRemoteAddress().toString();
            client.configureBlocking(true);

            // Read handshake
            ByteBuffer handshake = ByteBuffer.allocate(HANDSHAKE_SIZE);
            readFully(client, handshake);
            handshake.flip();
            int shardId = handshake.getInt();
            long startPosition = handshake.getLong();

            LOG.info(
                    "Relay connection from {}: shardId={}, "
                            + "startPosition={}",
                    clientAddr, shardId, startPosition);

            // Open tailer at requested position.
            // moveToIndex positions so the NEXT read returns
            // that entry. toStart() + skip is the fallback if
            // moveToIndex misbehaves on this Chronicle version.
            ExcerptTailer tailer = eventLogQueue.createTailer();
            if (startPosition > 0
                    && !tailer.moveToIndex(startPosition)) {
                LOG.warn("moveToIndex({}) failed; scanning "
                        + "from start", startPosition);
                tailer.toStart();
            }

            ByteBuffer sendBuffer =
                    ByteBuffer.allocate(
                            FRAME_HEADER_SIZE + MAX_ENTRY_SIZE);
            byte[] entryBytes = new byte[MAX_ENTRY_SIZE];

            // Stream loop using readingDocument() (Wire-level
            // API). This correctly advances the tailer after
            // each read, including after moveToIndex().
            // The lower-level readBytes() API has a known
            // interaction issue with moveToIndex() on Chronicle
            // Queue 5.25ea3 where the tailer re-reads the same
            // entry indefinitely.
            while (running && client.isOpen()) {
                boolean found = false;
                try (var dc = tailer.readingDocument()) {
                    if (dc.isPresent() && dc.wire() != null) {
                        var rawBytes = dc.wire().bytes();
                        int length =
                                (int) rawBytes.readRemaining();
                        if (length > 0
                                && length <= MAX_ENTRY_SIZE) {
                            rawBytes.read(
                                    entryBytes, 0, length);
                            sendBuffer.clear();
                            sendBuffer.putInt(length);
                            sendBuffer.put(
                                    entryBytes, 0, length);
                            sendBuffer.flip();
                            writeFully(client, sendBuffer);
                            found = true;
                        }
                    }
                }
                if (!found) {
                    for (int i = 0; i < SPIN_WAIT_ITERATIONS; i++) {
                        PollIdle.idle();
                    }
                }
            }
        } catch (final IOException e) {
            LOG.info("Relay client {} disconnected: {}",
                    clientAddr, e.getMessage());
        } catch (final Exception e) {
            LOG.warn("Relay connection {} error: {}",
                    clientAddr, e.getMessage());
        } finally {
            try {
                client.close();
            } catch (final IOException ignored) {
                // best-effort close
            }
            connectionThreads.remove(Thread.currentThread());
            LOG.info("Relay connection closed: {}", clientAddr);
        }
    }

    private static void readFully(
            final SocketChannel channel, final ByteBuffer buffer)
            throws IOException {
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer);
            if (read < 0) {
                throw new IOException("Channel closed during read");
            }
        }
    }

    private static void writeFully(
            final SocketChannel channel, final ByteBuffer buffer)
            throws IOException {
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    /// Functional interface for publishing the relay server address
    /// to a service registry (etcd). Avoids a compile-time jetcd
    /// dependency in `market-matching`.
    @FunctionalInterface
    public interface RelayAddressPublisher {

        /// Publishes the relay server address.
        ///
        /// @param host the bound host address
        /// @param port the bound port
        void publish(String host, int port);
    }
}
