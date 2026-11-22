/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.ByteBuffer;
import java.nio.file.Path;

import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0307 (ADR 049): the read-only reader of the matching transport's events queue reads what
/// matching wrote, after a position, and reads from the end when the position is not in the queue.
@Tag("unit")
class ChronicleTransportEventReaderTest {

    private static final SbeCodec CODEC = new SbeCodec();

    @TempDir
    Path dir;

    @Test
    @DisplayName("reads the events after a position and tracks its position")
    void readsTheEventsAfterAPositionAndTracksItsPosition() {
        Path events = dir.resolve("events");
        long[] indexes = new long[3];
        try (ChronicleQueue queue = queue(events)) {
            ExcerptAppender appender = queue.createAppender();
            indexes[0] = append(appender, 1L);
            indexes[1] = append(appender, 2L);
            indexes[2] = append(appender, 3L);
        }

        ChronicleTransportEventReader all = new ChronicleTransportEventReader(events, CODEC, 0L);
        try {
            assertThat(all.currentPosition()).isZero();
            assertThat(all.poll()).extracting(MatchingEvent::orderId).isEqualTo(1L);
            assertThat(all.currentPosition()).isEqualTo(indexes[0]);
            assertThat(all.poll()).extracting(MatchingEvent::orderId).isEqualTo(2L);
            assertThat(all.poll()).extracting(MatchingEvent::orderId).isEqualTo(3L);
            assertThat(all.currentPosition()).isEqualTo(indexes[2]);
            assertThat(all.poll()).isNull();
        } finally {
            all.close();
        }

        ChronicleTransportEventReader after = new ChronicleTransportEventReader(events, CODEC, indexes[1]);
        try {
            assertThat(after.currentPosition()).isEqualTo(indexes[1]);
            assertThat(after.poll()).extracting(MatchingEvent::orderId).as("the one after the position")
                    .isEqualTo(3L);
            assertThat(after.poll()).isNull();
        } finally {
            after.close();
        }
    }

    @Test
    @DisplayName("reads from the end when the position is not in the queue")
    void readsFromTheEndWhenThePositionIsNotInTheQueue() {
        Path events = dir.resolve("events-missing");
        long last;
        try (ChronicleQueue queue = queue(events)) {
            ExcerptAppender appender = queue.createAppender();
            append(appender, 1L);
            last = append(appender, 2L);
        }
        ChronicleTransportEventReader reader = new ChronicleTransportEventReader(events, CODEC, last + 1_000L);
        try {
            assertThat(reader.poll()).as("nothing before the end is read").isNull();
            try (ChronicleQueue queue = queue(events)) {
                append(queue.createAppender(), 9L);
            }
            assertThat(reader.poll()).extracting(MatchingEvent::orderId).as("what is written next")
                    .isEqualTo(9L);
        } finally {
            reader.close();
        }
    }

    private static ChronicleQueue queue(final Path events) {
        return ChronicleQueue.singleBuilder(events).rollCycle(LegacyRollCycles.DAILY).build();
    }

    private static long append(final ExcerptAppender appender, final long orderId) {
        ByteBuffer buffer = ByteBuffer.allocate(512);
        MutableMatchingEvent event = new MutableMatchingEvent().eventType(1).orderId(orderId).execType(2)
                .fillPrice(100L).fillQuantity(5L).leavesQuantity(0L).cumulativeQuantity(5L).eventSeqNo(orderId)
                .clOrdId("C" + orderId);
        int length = CODEC.encodeEvent(event, buffer, 0);
        try (DocumentContext dc = appender.writingDocument()) {
            dc.wire().bytes().write(buffer.array(), 0, length);
        }
        return appender.lastIndexAppended();
    }
}
