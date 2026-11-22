/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;

import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [EventLogWriter].
///
/// Verifies Chronicle Queue append, index assignment, and field
/// round-trip through the event log.
@Tag("unit")
class EventLogWriterTest {

    private EventLogWriter writer;

    @BeforeEach
    void setUp(final @TempDir Path tempDir) {
        writer = new EventLogWriter(
                tempDir.resolve("events").toString());
    }

    @AfterEach
    void tearDown() {
        if (writer != null) {
            writer.close();
        }
    }

    @Test
    @DisplayName("should return positive index when event appended")
    void shouldReturnPositiveIndexWhenEventAppended() {
        MatchingEvent event = buildEvent(1, 100L, 1);
        long index = writer.append(event);
        assertThat(index).isPositive();
    }

    @Test
    @DisplayName("should return distinct positive indexes when multiple appended")
    void shouldReturnDistinctPositiveIndexesWhenMultipleAppended() {
        long idx1 = writer.append(buildEvent(1, 100L, 0));
        long idx2 = writer.append(buildEvent(1, 101L, 0));
        long idx3 = writer.append(buildEvent(1, 102L, 0));

        assertThat(idx1).isPositive();
        assertThat(idx2).isPositive();
        assertThat(idx3).isPositive();
        assertThat(idx1).isNotEqualTo(idx2);
        assertThat(idx2).isNotEqualTo(idx3);
        assertThat(idx1).isNotEqualTo(idx3);
    }

    @Test
    @DisplayName("should round trip all fields when read back via tailer")
    void shouldRoundTripAllFieldsWhenReadBackViaTailer() {
        MatchingEvent event = new StubMatchingEvent(
                1, 0x0001_000000000001L, 2,
                15000L, 50L, 50L, 50L,
                42L, 1_000_000L, 2_000_000L, "ORD-001");

        writer.append(event);

        ExcerptTailer tailer = writer.queue().createTailer();
        try (DocumentContext dc = tailer.readingDocument()) {
            assertThat(dc.isPresent()).isTrue();
            var bytes = dc.wire().bytes();
            assertThat(bytes.readInt()).isEqualTo(1);
            assertThat(bytes.readLong())
                    .isEqualTo(0x0001_000000000001L);
            assertThat(bytes.readInt()).isEqualTo(2);
            assertThat(bytes.readLong()).isEqualTo(15000L);
            assertThat(bytes.readLong()).isEqualTo(50L);
            assertThat(bytes.readLong()).isEqualTo(50L);
            assertThat(bytes.readLong()).isEqualTo(50L);
            assertThat(bytes.readLong()).isEqualTo(42L);
            assertThat(bytes.readLong()).isEqualTo(1_000_000L);
            assertThat(bytes.readLong()).isEqualTo(2_000_000L);
            assertThat(bytes.readUtf8()).isEqualTo("ORD-001");
        }
    }

    @Test
    @DisplayName("should return minus one when no events written")
    void shouldReturnMinusOneWhenNoEventsWritten() {
        assertThat(writer.lastIndexAppended()).isEqualTo(-1L);
    }

    @Test
    @SuppressWarnings("NullAway")
    @DisplayName("should not throw when close called")
    void shouldNotThrowWhenCloseCalled() {
        writer.close();
        writer = null;
    }

    // -----------------------------------------------------------------
    // Test stub — avoids depending on market-transport at runtime
    // -----------------------------------------------------------------

    private static MatchingEvent buildEvent(
            final int eventType, final long orderId, final int execType) {
        return new StubMatchingEvent(
                eventType, orderId, execType,
                10000L, 100L, 0L, 100L,
                0L, System.nanoTime(), System.nanoTime(),
                "TEST");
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
