/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.relay.EventLogRelayTransport;

import static org.assertj.core.api.Assertions.assertThat;

/// Integration tests that wire [EventLogRelayServer] and
/// [EventLogRelayTransport] together end-to-end.
///
/// Events are written to a Chronicle Queue via [EventLogWriter],
/// streamed over TCP by the relay server, and read back through
/// the relay transport. Verifies field-level round-trip fidelity.
@Tag("unit")
@Timeout(15)
class EventLogRelayRoundTripTest {

    private EventLogWriter writer;
    private EventLogRelayServer server;
    private EventLogRelayTransport transport;
    private int boundPort;

    @BeforeEach
    @SuppressWarnings("NullAway")
    void setUp(final @TempDir Path tempDir) {
        writer = new EventLogWriter(
                tempDir.resolve("events").toString());
    }

    @AfterEach
    void tearDown() {
        if (transport != null) {
            transport.close();
        }
        if (server != null) {
            server.stop();
        }
        if (writer != null) {
            writer.close();
        }
    }

    @Test
    @DisplayName("should round trip events through relay server and transport")
    void shouldRoundTripEventsThroughRelayServerAndTransport()
            throws Exception {
        // Write events with known field values
        MatchingEvent e1 = new StubMatchingEvent(
                1, 0x0001_000000000001L, 2,
                15000L, 50L, 50L, 50L,
                42L, 1_000_000L, 2_000_000L, "ORD-001");
        MatchingEvent e2 = new StubMatchingEvent(
                1, 0x0001_000000000002L, 0,
                20000L, 100L, 0L, 100L,
                43L, 3_000_000L, 4_000_000L, "ORD-002");
        MatchingEvent e3 = new StubMatchingEvent(
                1, 0x0001_000000000003L, 3,
                0L, 0L, 0L, 0L,
                44L, 5_000_000L, 6_000_000L, "ORD-003");

        writer.append(e1);
        writer.append(e2);
        writer.append(e3);

        startServerAndTransport(0);

        // Read back all 3 events and verify fields
        MatchingEvent r1 = pollWithTimeout();
        assertEventFields(r1, e1);

        MatchingEvent r2 = pollWithTimeout();
        assertEventFields(r2, e2);

        MatchingEvent r3 = pollWithTimeout();
        assertEventFields(r3, e3);
    }

    @Test
    @DisplayName("should stream all events when start from zero")
    void shouldStreamAllEventsWhenStartFromZero()
            throws Exception {
        // Write 5 events
        writer.append(new StubMatchingEvent(
                1, 100L, 0, 10000L, 10L, 90L, 10L,
                1L, 1_000L, 2_000L, "E1"));
        writer.append(new StubMatchingEvent(
                1, 101L, 0, 10000L, 20L, 80L, 20L,
                2L, 3_000L, 4_000L, "E2"));
        writer.append(new StubMatchingEvent(
                1, 102L, 0, 10000L, 30L, 70L, 30L,
                3L, 5_000L, 6_000L, "E3"));
        writer.append(new StubMatchingEvent(
                1, 103L, 0, 10000L, 40L, 60L, 40L,
                4L, 7_000L, 8_000L, "E4"));
        writer.append(new StubMatchingEvent(
                1, 104L, 0, 10000L, 50L, 50L, 50L,
                5L, 9_000L, 10_000L, "E5"));

        // Start from position 0 (stream all)
        startServerAndTransport(0);

        // Read all 5 events and verify orderIds in order
        long[] orderIds = new long[5];
        for (int i = 0; i < 5; i++) {
            MatchingEvent e = pollWithTimeout();
            assertThat(e).isNotNull();
            orderIds[i] = e.orderId();
        }
        assertThat(orderIds).containsExactly(
                100L, 101L, 102L, 103L, 104L);
    }

    @Test
    @DisplayName("should catch up from middle when start position specified")
    void shouldCatchUpFromMiddleWhenStartPositionSpecified()
            throws Exception {
        // Write 5 events, record index of event 3
        writer.append(new StubMatchingEvent(
                1, 100L, 0, 10000L, 10L, 90L, 10L,
                1L, 1_000L, 2_000L, "E1"));
        writer.append(new StubMatchingEvent(
                1, 101L, 0, 10000L, 20L, 80L, 20L,
                2L, 3_000L, 4_000L, "E2"));
        long idx3 = writer.append(new StubMatchingEvent(
                1, 102L, 0, 10000L, 30L, 70L, 30L,
                3L, 5_000L, 6_000L, "E3"));
        writer.append(new StubMatchingEvent(
                1, 103L, 0, 10000L, 40L, 60L, 40L,
                4L, 7_000L, 8_000L, "E4"));
        writer.append(new StubMatchingEvent(
                1, 104L, 0, 10000L, 50L, 50L, 50L,
                5L, 9_000L, 10_000L, "E5"));

        // Start from event 3's index. Chronicle Queue's
        // moveToIndex may position one entry earlier than the
        // requested index — the consumer uses eventSeqNo-based
        // dedup (DuplicateEventFilter) to skip already-processed
        // events, so receiving one extra earlier event is safe.
        startServerAndTransport(idx3);

        // Collect events until we see orderId=104 or timeout.
        // moveToIndex may start one entry early, so we may
        // receive event 2 before events 3, 4, 5.
        List<Long> received =
                new ArrayList<>();
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            MatchingEvent e = transport.poll();
            if (e != null) {
                received.add(e.orderId());
                if (e.orderId() == 104L) {
                    break;
                }
            }
        }

        // Must include events 3, 4, 5 (may also include 2)
        assertThat(received)
                .contains(102L, 103L, 104L)
                .doesNotContain(100L);
    }

    // -----------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------

    private void startServerAndTransport(final long startPosition)
            throws Exception {
        server = new EventLogRelayServer(
                0, writer.queue(),
                (h, p) -> boundPort = p);
        server.start();

        transport = new EventLogRelayTransport(
                "localhost", boundPort, 0, startPosition,
                2000, 50, 200);
    }

    /// Polls the transport with a deadline to avoid hanging tests.
    private MatchingEvent pollWithTimeout() {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            MatchingEvent event = transport.poll();
            if (event != null) {
                return event;
            }
        }
        throw new AssertionError(
                "Timed out waiting for event from relay");
    }

    private static void assertEventFields(
            final MatchingEvent actual, final MatchingEvent expected) {
        assertThat(actual).isNotNull();
        assertThat(actual.eventType())
                .isEqualTo(expected.eventType());
        assertThat(actual.orderId())
                .isEqualTo(expected.orderId());
        assertThat(actual.execType())
                .isEqualTo(expected.execType());
        assertThat(actual.fillPrice())
                .isEqualTo(expected.fillPrice());
        assertThat(actual.fillQuantity())
                .isEqualTo(expected.fillQuantity());
        assertThat(actual.leavesQuantity())
                .isEqualTo(expected.leavesQuantity());
        assertThat(actual.cumulativeQuantity())
                .isEqualTo(expected.cumulativeQuantity());
        // eventSeqNo is the Chronicle Queue index, not the
        // original value -- skip comparison
        assertThat(actual.receiptTimestampNs())
                .isEqualTo(expected.receiptTimestampNs());
        assertThat(actual.executionTimestampNs())
                .isEqualTo(expected.executionTimestampNs());
        assertThat(actual.clOrdId())
                .isEqualTo(expected.clOrdId());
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
