/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.relay;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.EventLogTailer;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

/// TCP client that connects to an `EventLogRelayServer` and reads
/// length-prefixed event log entries, decoding them into
/// `MatchingEvent` instances.
///
/// Implements `EventLogTailer` so it can be injected by `market-app`
/// wherever a local Chronicle Queue tailer would be used in
/// Topology B.
///
/// On disconnect, reconnects with bounded exponential backoff and
/// resends the handshake at the last known position (no events are
/// lost because the server replays from the requested position).
///
/// Thread safety: NOT thread-safe. Called from a single consumer
/// thread.
public final class EventLogRelayTransport implements EventLogTailer {

    private static final Logger LOG =
            LoggerFactory.getLogger(EventLogRelayTransport.class);

    /// Handshake size: 4-byte shardId + 8-byte startPosition.
    private static final int HANDSHAKE_SIZE = 12;

    /// Frame header size: 4-byte big-endian length prefix.
    private static final int FRAME_HEADER_SIZE = 4;

    /// Maximum payload size (256 KB — matches server limit).
    private static final int MAX_PAYLOAD_SIZE = 256 * 1024;

    private final String host;
    private final int port;
    private final int shardId;
    private final int connectTimeoutMs;
    private final int backoffInitialMs;
    private final int backoffMaxMs;

    private final ByteBuffer headerBuffer =
            ByteBuffer.allocate(FRAME_HEADER_SIZE);
    private final ByteBuffer payloadBuffer =
            ByteBuffer.allocate(MAX_PAYLOAD_SIZE)
                    .order(ByteOrder.LITTLE_ENDIAN);
    private final ByteBuffer handshakeBuffer =
            ByteBuffer.allocate(HANDSHAKE_SIZE);
    private final MutableMatchingEvent reusableEvent =
            new MutableMatchingEvent();

    private @Nullable SocketChannel channel;
    private long currentPosition;
    private boolean connected;

    /// Creates an event log relay transport.
    ///
    /// @param hostArg relay server host
    /// @param portArg relay server port
    /// @param shardIdArg the matching shard to tail
    /// @param startPosition the event log position to start from
    /// @param connectTimeoutMsArg TCP connect timeout in milliseconds
    /// @param backoffInitialMsArg initial reconnect backoff in
    ///        milliseconds
    /// @param backoffMaxMsArg maximum reconnect backoff in milliseconds
    public EventLogRelayTransport(
            final String hostArg, final int portArg,
            final int shardIdArg, final long startPosition,
            final int connectTimeoutMsArg,
            final int backoffInitialMsArg, final int backoffMaxMsArg) {
        this.host = hostArg;
        this.port = portArg;
        this.shardId = shardIdArg;
        this.currentPosition = startPosition;
        this.connectTimeoutMs = connectTimeoutMsArg;
        this.backoffInitialMs = backoffInitialMsArg;
        this.backoffMaxMs = backoffMaxMsArg;
    }

    @Override
    public @Nullable MatchingEvent poll() {
        SocketChannel ch = connectedChannel();
        if (ch == null) {
            return null;
        }
        try {
            return readFrame(ch);
        } catch (final IOException e) {
            handleDisconnect(e.getMessage());
            return null;
        }
    }

    /// The channel to the relay server, connecting first if not connected.
    ///
    /// @return the channel, or `null` if not connected (interrupted while connecting)
    private @Nullable SocketChannel connectedChannel() {
        if (!connected) {
            reconnect();
        }
        SocketChannel ch = channel;
        if (!connected || ch == null) {
            connected = false;
            return null;
        }
        return ch;
    }

    /// Reads one length-prefixed frame and decodes its event.
    ///
    /// @param ch the connected channel
    /// @return the event, or `null` if none was read (the connection is then dropped, except when
    ///     no data was available)
    /// @throws IOException if the channel fails or closes mid-frame
    private @Nullable MatchingEvent readFrame(final SocketChannel ch) throws IOException {
        // Read 4-byte length header
        headerBuffer.clear();
        int headerRead = readAvailable(ch, headerBuffer);
        if (headerRead == 0) {
            return null; // no data available
        }
        if (headerRead < 0) {
            handleDisconnect("Server closed connection");
            return null;
        }
        // Finish reading header if partial
        if (headerBuffer.hasRemaining()) {
            readFully(ch, headerBuffer);
        }
        headerBuffer.flip();
        int payloadSize = headerBuffer.getInt();
        if (payloadSize <= 0
                || payloadSize > MAX_PAYLOAD_SIZE) {
            handleDisconnect(
                    "Invalid payload size: " + payloadSize);
            return null;
        }

        // Read payload
        payloadBuffer.clear();
        payloadBuffer.limit(payloadSize);
        readFully(ch, payloadBuffer);
        payloadBuffer.flip();

        // Decode event from raw Chronicle Queue entry bytes
        // (same format as EventLogWriter.append())
        decodeEvent(payloadBuffer, reusableEvent);
        currentPosition = reusableEvent.eventSeqNo();
        return reusableEvent;
    }

    @Override
    public long currentPosition() {
        return currentPosition;
    }

    /// Closes the transport and releases the socket.
    @Override
    public void close() {
        connected = false;
        SocketChannel ch = channel;
        if (ch != null) {
            try {
                ch.close();
            } catch (final IOException ignored) {
                // best-effort close
            }
            channel = null;
        }
    }

    private void reconnect() {
        int backoff = backoffInitialMs;
        while (!connected) {
            try {
                SocketChannel ch = SocketChannel.open();
                ch.configureBlocking(true);
                ch.socket().connect(
                        new InetSocketAddress(host, port),
                        connectTimeoutMs);

                // Send handshake
                handshakeBuffer.clear();
                handshakeBuffer.putInt(shardId);
                handshakeBuffer.putLong(currentPosition);
                handshakeBuffer.flip();
                writeFully(ch, handshakeBuffer);

                channel = ch;
                connected = true;
                LOG.info(
                        "Connected to relay server {}:{}, "
                                + "shardId={}, position={}",
                        host, port, shardId, currentPosition);
                return;
            } catch (final IOException e) {
                LOG.warn(
                        "Relay connect to {}:{} failed (backoff="
                                + "{}ms): {}",
                        host, port, backoff, e.getMessage());
                try {
                    Thread.sleep(backoff);
                } catch (final InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                backoff = Math.min(backoff * 2, backoffMaxMs);
            }
        }
    }

    private void handleDisconnect(final @Nullable String reason) {
        LOG.warn("Relay disconnected: {}", reason);
        connected = false;
        SocketChannel ch = channel;
        if (ch != null) {
            try {
                ch.close();
            } catch (final IOException ignored) {
                // best-effort close
            }
            channel = null;
        }
    }

    /// Decodes raw Chronicle Queue entry bytes into a
    /// `MutableMatchingEvent`. The byte layout matches
    /// `EventLogWriter.append()`. Chronicle Wire uses
    /// little-endian byte order for all numeric fields.
    /// The buffer must have `ByteOrder.LITTLE_ENDIAN` set.
    private static void decodeEvent(
            final ByteBuffer buffer, final MutableMatchingEvent event) {
        event.reset();
        event.eventType(buffer.getInt());
        event.orderId(buffer.getLong());
        event.execType(buffer.getInt());
        event.fillPrice(buffer.getLong());
        event.fillQuantity(buffer.getLong());
        event.leavesQuantity(buffer.getLong());
        event.cumulativeQuantity(buffer.getLong());
        event.eventSeqNo(buffer.getLong());
        event.receiptTimestampNs(buffer.getLong());
        event.executionTimestampNs(buffer.getLong());
        // Read UTF-8 clOrdId (Chronicle Wire format: length-prefixed)
        if (buffer.hasRemaining()) {
            event.clOrdId(readStopBitString(buffer));
        }
    }

    /// Reads a Chronicle Wire stop-bit encoded UTF-8 string from the
    /// buffer. Chronicle Wire uses a stop-bit length prefix followed
    /// by UTF-8 bytes.
    private static String readStopBitString(final ByteBuffer buffer) {
        long len = readStopBitLong(buffer);
        if (len <= 0) {
            return "";
        }
        int strLen = (int) len;
        byte[] bytes = new byte[strLen];
        buffer.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /// Reads a stop-bit encoded long from the buffer. Each byte
    /// contributes 7 data bits; the high bit indicates continuation.
    private static long readStopBitLong(final ByteBuffer buffer) {
        long result = 0;
        int shift = 0;
        while (buffer.hasRemaining()) {
            byte b = buffer.get();
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return result;
            }
            shift += 7;
        }
        return result;
    }

    /// Reads bytes into the buffer until it is full. Returns -1 on
    /// EOF.
    private static void readFully(
            final SocketChannel ch, final ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            int read = ch.read(buffer);
            if (read < 0) {
                throw new IOException(
                        "Channel closed during read");
            }
        }
    }

    /// Attempts a single non-blocking-style read. Returns bytes read,
    /// 0 if no data, or -1 on EOF. The channel is blocking, so this
    /// delegates to a normal read; a return of 0 means the OS had no
    /// data ready.
    private static int readAvailable(
            final SocketChannel ch, final ByteBuffer buffer) throws IOException {
        return ch.read(buffer);
    }

    private static void writeFully(
            final SocketChannel ch, final ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            ch.write(buffer);
        }
    }
}
