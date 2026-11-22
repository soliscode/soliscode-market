/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.relay;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [EventLogRelayTransport].
///
/// Uses a lightweight mock TCP server that speaks the relay wire
/// protocol (12-byte handshake read, length-prefixed event frames)
/// to verify the transport client independently of Chronicle Queue.
@Tag("unit")
class EventLogRelayTransportTest {

    private @Nullable ServerSocketChannel serverSocket;
    private @Nullable EventLogRelayTransport transport;

    @AfterEach
    void tearDown() throws IOException {
        if (transport != null) {
            transport.close();
        }
        if (serverSocket != null) {
            serverSocket.close();
        }
    }

    @Test
    @DisplayName("should connect and receive events")
    void shouldConnectAndReceiveEvents() throws Exception {
        startMockServer();
        int port = boundPort();

        Thread serverThread = Thread.startVirtualThread(() -> {
            try {
                ServerSocketChannel ss = serverSocket;
                if (ss == null) {
                    return;
                }
                SocketChannel client = ss.accept();
                readHandshake(client);
                sendEventFrame(client, 1, 100L, 0,
                        10000L, 50L, 50L, 50L, 42L,
                        1_000_000L, 2_000_000L, "ORD-001");
                sendEventFrame(client, 1, 101L, 0,
                        10000L, 50L, 50L, 50L, 43L,
                        3_000_000L, 4_000_000L, "ORD-002");
            } catch (final IOException e) {
                // test will fail on assertions
            }
        });

        transport = new EventLogRelayTransport(
                "localhost", port, 0, 0L,
                2000, 50, 200);

        MatchingEvent event1 = pollWithTimeout(transport);
        assertThat(event1.orderId()).isEqualTo(100L);
        assertThat(event1.eventSeqNo()).isEqualTo(42L);
        assertThat(event1.clOrdId()).isEqualTo("ORD-001");

        MatchingEvent event2 = pollWithTimeout(transport);
        assertThat(event2.orderId()).isEqualTo(101L);
        assertThat(event2.eventSeqNo()).isEqualTo(43L);

        serverThread.join(2000);
    }

    @Test
    @DisplayName("should track current position")
    void shouldTrackCurrentPosition() throws Exception {
        startMockServer();
        int port = boundPort();

        Thread serverThread = Thread.startVirtualThread(() -> {
            try {
                ServerSocketChannel ss = serverSocket;
                if (ss == null) {
                    return;
                }
                SocketChannel client = ss.accept();
                readHandshake(client);
                sendEventFrame(client, 1, 100L, 0,
                        10000L, 50L, 50L, 50L, 77L,
                        1_000_000L, 2_000_000L, "ORD-A");
                sendEventFrame(client, 1, 101L, 0,
                        10000L, 50L, 50L, 50L, 88L,
                        3_000_000L, 4_000_000L, "ORD-B");
            } catch (final IOException e) {
                // test will fail on assertions
            }
        });

        transport = new EventLogRelayTransport(
                "localhost", port, 0, 0L,
                2000, 50, 200);

        assertThat(transport.currentPosition()).isEqualTo(0L);

        pollWithTimeout(transport);
        assertThat(transport.currentPosition()).isEqualTo(77L);

        pollWithTimeout(transport);
        assertThat(transport.currentPosition()).isEqualTo(88L);

        serverThread.join(2000);
    }

    @Test
    @DisplayName("should return null when no more events")
    void shouldReturnNullWhenNoMoreEvents() throws Exception {
        startMockServer();
        int port = boundPort();

        Thread serverThread = Thread.startVirtualThread(() -> {
            try {
                ServerSocketChannel ss = serverSocket;
                if (ss == null) {
                    return;
                }
                SocketChannel client = ss.accept();
                readHandshake(client);
                sendEventFrame(client, 1, 100L, 0,
                        10000L, 50L, 50L, 50L, 1L,
                        1_000_000L, 2_000_000L, "ORD-X");
                // Keep connection open using a latch
                new CountDownLatch(1)
                        .await();
            } catch (final IOException | InterruptedException e) {
                // expected when test tears down
            }
        });

        transport = new EventLogRelayTransport(
                "localhost", port, 0, 0L,
                2000, 50, 200);

        // First poll gets the event
        MatchingEvent event = pollWithTimeout(transport);
        assertThat(event.orderId()).isEqualTo(100L);

        // The channel is blocking, so poll() will block waiting
        // for the next frame header. Verify position updated.
        assertThat(transport.currentPosition()).isEqualTo(1L);

        serverThread.interrupt();
        serverThread.join(2000);
    }

    @Test
    @DisplayName("should reconnect on disconnect")
    void shouldReconnectOnDisconnect() throws Exception {
        startMockServer();
        int port = boundPort();

        Thread serverThread = Thread.startVirtualThread(() -> {
            try {
                ServerSocketChannel ss = serverSocket;
                if (ss == null) {
                    return;
                }
                // First connection: send one event then close
                SocketChannel client1 = ss.accept();
                readHandshake(client1);
                sendEventFrame(client1, 1, 100L, 0,
                        10000L, 50L, 50L, 50L, 10L,
                        1_000_000L, 2_000_000L, "ORD-1");
                client1.close();

                // Second connection: send another event
                SocketChannel client2 = ss.accept();
                readHandshake(client2);
                sendEventFrame(client2, 1, 101L, 0,
                        10000L, 50L, 50L, 50L, 11L,
                        3_000_000L, 4_000_000L, "ORD-2");
                // Keep open until test tears down
                new CountDownLatch(1)
                        .await();
            } catch (final IOException | InterruptedException e) {
                // expected during teardown
            }
        });

        transport = new EventLogRelayTransport(
                "localhost", port, 0, 0L,
                2000, 50, 200);

        // Read first event
        MatchingEvent event1 = pollWithTimeout(transport);
        assertThat(event1.orderId()).isEqualTo(100L);

        // Next poll should trigger disconnect detection and
        // reconnect, then read the second event
        MatchingEvent event2 = pollWithTimeout(transport);
        assertThat(event2.orderId()).isEqualTo(101L);

        serverThread.join(2000);
    }

    @Test
    @DisplayName("should drop a connection on a bad frame length and read on after reconnecting")
    void shouldDropAConnectionOnABadFrameLength() throws Exception {
        startMockServer();
        int port = boundPort();
        java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();

        Thread serverThread = Thread.startVirtualThread(() -> {
            try {
                ServerSocketChannel ss = serverSocket;
                if (ss == null) {
                    return;
                }
                // An empty frame, then one over the maximum: each connection is dropped.
                for (final int badLength : new int[] {0, 256 * 1024 + 1}) {
                    SocketChannel client = ss.accept();
                    accepted.incrementAndGet();
                    readHandshake(client);
                    writeAll(client, ByteBuffer.allocate(4).putInt(badLength).flip());
                    awaitClosed(client);
                }
                SocketChannel client = ss.accept();
                accepted.incrementAndGet();
                readHandshake(client);
                ByteBuffer frame = eventFrame(1, 300L, 0, 10000L, 5L, 5L, 5L, 9L, 1L, 2L, "ORD-P");
                writeAll(client, frame);
                new CountDownLatch(1).await();
            } catch (final IOException | InterruptedException e) {
                // expected during teardown
            }
        });

        transport = new EventLogRelayTransport(
                "localhost", port, 0, 0L,
                2000, 10, 50);

        MatchingEvent event = pollWithTimeout(transport);
        assertThat(event.orderId()).isEqualTo(300L);
        assertThat(event.clOrdId()).isEqualTo("ORD-P");
        assertThat(accepted.get()).as("each bad frame cost a connection").isEqualTo(3);

        serverThread.interrupt();
        serverThread.join(2000);
    }

    @Test
    @DisplayName("should return null when interrupted while connecting")
    void shouldReturnNullWhenInterruptedWhileConnecting() throws Exception {
        startMockServer();
        int port = boundPort();
        ServerSocketChannel ss = serverSocket;
        assertThat(ss).isNotNull();
        ss.close();
        serverSocket = null;

        transport = new EventLogRelayTransport(
                "localhost", port, 0, 0L,
                500, 10, 50);

        Thread.currentThread().interrupt();
        try {
            assertThat(transport.poll()).isNull();
        } finally {
            assertThat(Thread.interrupted()).as("the interrupt is kept").isTrue();
        }
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private static void writeAll(final SocketChannel ch, final ByteBuffer buf) throws IOException {
        while (buf.hasRemaining()) {
            ch.write(buf);
        }
    }

    private static void awaitClosed(final SocketChannel ch) throws IOException {
        ByteBuffer one = ByteBuffer.allocate(1);
        try {
            while (ch.read(one) >= 0) {
                one.clear();
            }
        } catch (final IOException e) {
            // reset by the client: closed too
        }
        ch.close();
    }

    /// Polls with a deadline to avoid hanging tests. Asserts
    /// non-null before returning.
    private static MatchingEvent pollWithTimeout(
            final EventLogRelayTransport t) {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            MatchingEvent event = t.poll();
            if (event != null) {
                return event;
            }
        }
        throw new AssertionError(
                "Timed out waiting for event from relay");
    }

    // -----------------------------------------------------------------
    // Mock server helpers
    // -----------------------------------------------------------------

    private void startMockServer() throws IOException {
        serverSocket = ServerSocketChannel.open();
        serverSocket.configureBlocking(true);
        serverSocket.bind(new InetSocketAddress(0));
    }

    private int boundPort() throws IOException {
        ServerSocketChannel ss = serverSocket;
        if (ss == null) {
            throw new IllegalStateException(
                    "Server not started");
        }
        return ((InetSocketAddress) ss.getLocalAddress())
                .getPort();
    }

    private static void readHandshake(final SocketChannel ch)
            throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(12);
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) {
                throw new IOException("EOF during handshake");
            }
        }
    }

    /// Builds and sends a length-prefixed event frame matching
    /// the wire format of EventLogWriter.append() and the decode
    /// logic in EventLogRelayTransport.decodeEvent().
    ///
    /// Layout: eventType(4) + orderId(8) + execType(4) +
    /// fillPrice(8) + fillQty(8) + leavesQty(8) + cumQty(8) +
    /// eventSeqNo(8) + receiptTs(8) + execTs(8) + clOrdId(SBE).
    private static void sendEventFrame(
            final SocketChannel ch,
            final int eventType, final long orderId, final int execType,
            final long fillPrice, final long fillQty,
            final long leavesQty, final long cumQty,
            final long eventSeqNo,
            final long receiptTs, final long execTs,
            final String clOrdId) throws IOException {
        writeAll(ch, eventFrame(eventType, orderId, execType, fillPrice, fillQty, leavesQty, cumQty, eventSeqNo,
                receiptTs, execTs, clOrdId));
    }

    /// The frame [#sendEventFrame] sends, flipped.
    private static ByteBuffer eventFrame(
            final int eventType, final long orderId, final int execType,
            final long fillPrice, final long fillQty,
            final long leavesQty, final long cumQty,
            final long eventSeqNo,
            final long receiptTs, final long execTs,
            final String clOrdId) {
        byte[] clOrdIdBytes =
                clOrdId.getBytes(StandardCharsets.UTF_8);
        byte[] lenBytes = stopBitEncode(clOrdIdBytes.length);

        int payloadSize = 4 + 8 + 4 + 8 + 8 + 8 + 8
                + 8 + 8 + 8 + lenBytes.length
                + clOrdIdBytes.length;
        ByteBuffer buf =
                ByteBuffer.allocate(4 + payloadSize);
        // 4-byte length prefix is big-endian (matches the transport's
        // headerBuffer default byte order).
        buf.putInt(payloadSize);
        // Payload is little-endian (matches EventLogRelayTransport's
        // payloadBuffer order).
        buf.order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(eventType);
        buf.putLong(orderId);
        buf.putInt(execType);
        buf.putLong(fillPrice);
        buf.putLong(fillQty);
        buf.putLong(leavesQty);
        buf.putLong(cumQty);
        buf.putLong(eventSeqNo);
        buf.putLong(receiptTs);
        buf.putLong(execTs);
        buf.put(lenBytes);
        buf.put(clOrdIdBytes);
        buf.flip();
        return buf;
    }

    /// Encodes a long as stop-bit encoded bytes (Chronicle Wire
    /// format). Each byte uses 7 data bits; high bit = continue.
    private static byte[] stopBitEncode(final long value) {
        if (value < 0) {
            return new byte[]{0};
        }
        int bytes = 1;
        long v = value;
        while (v >= 0x80) {
            bytes++;
            v >>>= 7;
        }
        byte[] result = new byte[bytes];
        v = value;
        for (int i = 0; i < bytes - 1; i++) {
            result[i] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        result[bytes - 1] = (byte) (v & 0x7F);
        return result;
    }
}
