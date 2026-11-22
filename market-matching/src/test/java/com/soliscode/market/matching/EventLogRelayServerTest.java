/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [EventLogRelayServer].
///
/// Verifies TCP relay of Chronicle Queue event log entries:
/// connection handling, position-based streaming, client
/// disconnect resilience, and address publication callback.
///
/// Covers connection handling, position-based streaming, client
/// disconnect resilience, and address publication callback.
@Tag("unit")
@Timeout(value = 10, unit = TimeUnit.SECONDS)
class EventLogRelayServerTest {

    private EventLogWriter writer;
    private ChronicleQueue queue;
    private EventLogRelayServer server;

    /// Port the server actually bound to (discovered after start).
    private int boundPort;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp(final @TempDir Path tempDir) {
        writer = new EventLogWriter(
                tempDir.resolve("events").toString());
        queue = writer.queue();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
        if (writer != null) {
            writer.close();
        }
    }

    @Test
    @DisplayName("should accept connection and stream events")
    void shouldAcceptConnectionAndStreamEvents()
            throws Exception {
        // Write 3 events
        MatchingEvent e1 = buildEvent(1, 100L, 0, 1001L);
        MatchingEvent e2 = buildEvent(1, 101L, 0, 1002L);
        MatchingEvent e3 = buildEvent(1, 102L, 0, 1003L);
        writer.append(e1);
        writer.append(e2);
        writer.append(e3);

        startServer(0);

        try (SocketChannel client = connectAndHandshake(0, 0)) {
            // Read 3 length-prefixed frames
            for (int i = 0; i < 3; i++) {
                ByteBuffer frame = readFrame(client);
                assertThat(frame).isNotNull();
                assertThat(frame.remaining())
                        .isGreaterThan(0);
            }
        }
    }

    @Test
    @DisplayName("should stream from requested position")
    void shouldStreamFromRequestedPosition() throws Exception {
        // Write 5 events and record index of event 3
        writer.append(buildEvent(1, 100L, 0, 1001L));
        writer.append(buildEvent(1, 101L, 0, 1002L));
        long idx3 = writer.append(
                buildEvent(1, 102L, 0, 1003L));
        writer.append(buildEvent(1, 103L, 0, 1004L));
        writer.append(buildEvent(1, 104L, 0, 1005L));

        startServer(0);

        try (SocketChannel client =
                     connectAndHandshake(0, idx3)) {
            // Should receive events 3, 4, 5 (3 events)
            int count = 0;
            for (int i = 0; i < 3; i++) {
                ByteBuffer frame = readFrame(client);
                assertThat(frame).isNotNull();
                count++;
            }
            assertThat(count).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("should handle client disconnect gracefully")
    void shouldHandleClientDisconnectGracefully()
            throws Exception {
        // Write some events
        writer.append(buildEvent(1, 100L, 0, 1001L));
        writer.append(buildEvent(1, 101L, 0, 1002L));

        startServer(0);

        // Connect and read one event, then disconnect abruptly
        SocketChannel client = connectAndHandshake(0, 0);
        readFrame(client);
        client.close();

        // Server should still be running -- verify by connecting
        // a new client (the accept loop handles IOException from
        // disconnected clients without stopping)
        try (SocketChannel client2 =
                     connectAndHandshake(0, 0)) {
            ByteBuffer frame = readFrame(client2);
            assertThat(frame).isNotNull();
        }
    }

    @Test
    @DisplayName("should stream from the start when the requested position is not in the log")
    void shouldStreamFromTheStartWhenTheRequestedPositionIsNotInTheLog() throws Exception {
        writer.append(buildEvent(1, 100L, 0, 1001L));
        long last = writer.append(buildEvent(1, 101L, 0, 1002L));
        startServer(0);
        ByteBuffer first;
        try (SocketChannel fromStart = connectAndHandshake(0, 0)) {
            first = readFrame(fromStart);
        }

        try (SocketChannel client = connectAndHandshake(0, last + 1_000_000L)) {
            assertThat(readFrame(client)).as("the first entry again").isEqualTo(first);
            assertThat(readFrame(client)).isNotNull();
        }
    }

    @Test
    @DisplayName("should drop a client that hangs up during its handshake and serve the next")
    void shouldDropAClientThatHangsUpDuringItsHandshakeAndServeTheNext() throws Exception {
        writer.append(buildEvent(1, 100L, 0, 1001L));
        startServer(0);

        try (SocketChannel halfway = SocketChannel.open(new InetSocketAddress("localhost", boundPort))) {
            halfway.write(ByteBuffer.allocate(4)); // 4 of the 12 handshake bytes
        }

        try (SocketChannel client = connectAndHandshake(0, 0)) {
            assertThat(readFrame(client)).isNotNull();
        }
    }

    @Test
    @DisplayName("should skip an entry too large to relay")
    void shouldSkipAnEntryTooLargeToRelay() throws Exception {
        ByteBuffer expected;
        writer.append(buildEvent(1, 100L, 0, 1001L));
        startServer(0);
        try (SocketChannel probe = connectAndHandshake(0, 0)) {
            expected = readFrame(probe); // the size of an ordinary entry
        }
        ExcerptAppender appender = queue.createAppender();
        try (DocumentContext dc = appender.writingDocument()) {
            dc.wire().bytes().write(new byte[300 * 1024]);
        }
        writer.append(buildEvent(1, 101L, 0, 1002L));

        try (SocketChannel client = connectAndHandshake(0, 0)) {
            assertThat(readFrame(client).remaining()).isEqualTo(expected.remaining());
            assertThat(readFrame(client).remaining()).as("the large entry is passed over")
                    .isEqualTo(expected.remaining());
        }
    }

    @Test
    @DisplayName("should publish address on start")
    void shouldPublishAddressOnStart() throws Exception {
        AtomicReference<String> publishedHost =
                new AtomicReference<>();
        AtomicInteger publishedPort = new AtomicInteger(-1);

        server = new EventLogRelayServer(
                0, queue,
                (host, port) -> {
                    publishedHost.set(host);
                    publishedPort.set(port);
                });
        server.start();

        assertThat(publishedHost.get()).isNotNull();
        assertThat(publishedHost.get()).isNotEmpty();
        assertThat(publishedPort.get()).isGreaterThan(0);
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private void startServer(final int port) throws IOException {
        server = new EventLogRelayServer(
                port, queue, (h, p) -> boundPort = p);
        server.start();
    }

    private SocketChannel connectAndHandshake(
            final int shardId, final long startPosition)
            throws IOException {
        SocketChannel ch = SocketChannel.open();
        ch.configureBlocking(true);
        ch.connect(new InetSocketAddress(
                "localhost", boundPort));

        ByteBuffer handshake = ByteBuffer.allocate(12);
        handshake.putInt(shardId);
        handshake.putLong(startPosition);
        handshake.flip();
        while (handshake.hasRemaining()) {
            ch.write(handshake);
        }
        return ch;
    }

    private ByteBuffer readFrame(final SocketChannel ch)
            throws IOException {
        ByteBuffer header = ByteBuffer.allocate(4);
        readFully(ch, header);
        header.flip();
        int length = header.getInt();
        assertThat(length).isGreaterThan(0);

        ByteBuffer payload = ByteBuffer.allocate(length);
        readFully(ch, payload);
        payload.flip();
        return payload;
    }

    private static void readFully(
            final SocketChannel ch, final ByteBuffer buffer)
            throws IOException {
        while (buffer.hasRemaining()) {
            int read = ch.read(buffer);
            if (read < 0) {
                throw new IOException(
                        "Channel closed during read");
            }
        }
    }

    private static MatchingEvent buildEvent(
            final int eventType, final long orderId,
            final int execType, final long seqNo) {
        return new StubMatchingEvent(
                eventType, orderId, execType,
                10000L, 100L, 0L, 100L,
                seqNo, System.nanoTime(),
                System.nanoTime(), "TEST-" + orderId);
    }

    /// Minimal [MatchingEvent] implementation for test use.
    record StubMatchingEvent(
            int eventType,
            long orderId,
            int execType,
            long fillPrice,
            long fillQuantity,
            long leavesQuantity,
            long cumulativeQuantity,
            long eventSeqNo,
            long receiptTimestampNs,
            long executionTimestampNs,
            String clOrdId) implements MatchingEvent {}
}
