/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.transport.chronicle;

import java.nio.file.Path;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.rollcycles.LegacyRollCycles;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Edge cases of the read-side event-log and book-changed-log decoders
/// (T-0188). The writer/reader layout contract itself is covered against the
/// real writers in `market-event-feed-core`'s `VenueSourcesContractTest`.
class ChronicleLogCodecsTest {

    @TempDir
    Path tmp;

    @Test
    @DisplayName("event log codec empty entry is not decoded")
    void eventLogCodecEmptyEntryIsNotDecoded() {
        assertThat(EventLogRecordCodec.decode(Bytes.allocateElasticOnHeap(), new MutableMatchingEvent())).isFalse();
        assertThat(EventLogRecordCodec.decodeWithClOrdId(Bytes.allocateElasticOnHeap(), new MutableMatchingEvent()))
                .isFalse();
    }

    @Test
    @DisplayName("event log codec decode with cl ord id reads the trailing string")
    void eventLogCodecDecodeWithClOrdIdReadsTheTrailingString() {
        Bytes<?> bytes = eventLogEntry(5L, "ORD-1");
        MutableMatchingEvent event = new MutableMatchingEvent();

        assertThat(EventLogRecordCodec.decodeWithClOrdId(bytes, event)).isTrue();
        assertThat(event.orderId()).isEqualTo(5L);
        assertThat(event.clOrdId()).isEqualTo("ORD-1");
    }

    @Test
    @DisplayName("event log codec reads the trailing fill id with and without decoding cl ord id")
    void eventLogCodecReadsTheTrailingFillIdWithAndWithoutDecodingClOrdId() {
        for (final String clOrdId : new String[] {"ORD-1", ""}) {
            MutableMatchingEvent skipped = new MutableMatchingEvent();
            Bytes<?> first = eventLogEntry(5L, clOrdId);
            first.writeLong(42L << 20 | 1L);
            assertThat(EventLogRecordCodec.decode(first, skipped)).isTrue();
            assertThat(skipped.fillId()).as("decode, clOrdId='%s'", clOrdId).isEqualTo(42L << 20 | 1L);
            assertThat(first.readRemaining()).isZero();

            MutableMatchingEvent full = new MutableMatchingEvent();
            Bytes<?> second = eventLogEntry(5L, clOrdId);
            second.writeLong(7L);
            assertThat(EventLogRecordCodec.decodeWithClOrdId(second, full)).isTrue();
            assertThat(full.clOrdId()).isEqualTo(clOrdId);
            assertThat(full.fillId()).isEqualTo(7L);
        }
    }

    @Test
    @DisplayName("event log codec reads the trailing refusal marker with and without decoding cl ord id")
    void eventLogCodecReadsTheTrailingRefusalMarkerWithAndWithoutDecodingClOrdId() {
        for (final String clOrdId : new String[] {"ORD-1", ""}) {
            MutableMatchingEvent skipped = new MutableMatchingEvent();
            Bytes<?> first = eventLogEntry(5L, clOrdId);
            first.writeLong(0L);
            first.writeByte((byte) 3);
            first.writeByte((byte) 4);
            assertThat(EventLogRecordCodec.decode(first, skipped)).isTrue();
            assertThat(skipped.refusedCommandType()).as("decode, clOrdId='%s'", clOrdId).isEqualTo(3);
            assertThat(skipped.refusalReason()).isEqualTo(4);
            assertThat(skipped.isRequestRefusal()).isTrue();
            assertThat(first.readRemaining()).isZero();

            MutableMatchingEvent full = new MutableMatchingEvent();
            Bytes<?> second = eventLogEntry(5L, clOrdId);
            second.writeLong(0L);
            second.writeByte((byte) 2);
            second.writeByte((byte) 1);
            assertThat(EventLogRecordCodec.decodeWithClOrdId(second, full)).isTrue();
            assertThat(full.refusedCommandType()).isEqualTo(2);
            assertThat(full.refusalReason()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("event log codec entry written before T0219 decodes as not a refusal")
    void eventLogCodecEntryWrittenBeforeT0219DecodesAsNotARefusal() {
        // An entry that ends at the fill id (T-0209 format), read into a reused event.
        MutableMatchingEvent event = new MutableMatchingEvent().refusal(3, 4);
        Bytes<?> bytes = eventLogEntry(5L, "ORD-1");
        bytes.writeLong(7L);

        assertThat(EventLogRecordCodec.decode(bytes, event)).isTrue();
        assertThat(event.fillId()).isEqualTo(7L);
        assertThat(event.refusedCommandType()).isZero();
        assertThat(event.refusalReason()).isZero();
        assertThat(event.isRequestRefusal()).isFalse();
    }

    @Test
    @DisplayName("event log codec entry written before T0209 decodes with fill id zero")
    void eventLogCodecEntryWrittenBeforeT0209DecodesWithFillIdZero() {
        MutableMatchingEvent event = new MutableMatchingEvent().fillId(99L);

        assertThat(EventLogRecordCodec.decode(eventLogEntry(5L, "ORD-1"), event)).isTrue();
        assertThat(event.orderId()).isEqualTo(5L);
        assertThat(event.fillId()).isZero();
    }

    @Test
    @DisplayName("chronicle event log tailer reads entries and tracks position")
    void chronicleEventLogTailerReadsEntriesAndTracksPosition() {
        Path dir = tmp.resolve("events");
        long index;
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build()) {
            ExcerptAppender appender = queue.createAppender();
            try (DocumentContext dc = appender.writingDocument()) {
                dc.wire().bytes().write(eventLogEntry(9L, ""));
            }
            index = appender.lastIndexAppended();

            ChronicleEventLogTailer tailer = new ChronicleEventLogTailer(queue.createTailer());
            MatchingEvent event = tailer.poll();
            assertThat(event).isNotNull();
            assertThat(event.orderId()).isEqualTo(9L);
            assertThat(tailer.currentPosition()).isEqualTo(index);
            assertThat(tailer.poll()).isNull();
        }
    }

    @Test
    @DisplayName("chronicle event log tailer without a shard gives its events no journal identity")
    void chronicleEventLogTailerWithoutAShardGivesNoJournalIdentity() {
        Path dir = tmp.resolve("events-skip");
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build()) {
            ExcerptAppender appender = queue.createAppender();
            try (DocumentContext dc = appender.writingDocument()) {
                dc.wire().bytes().write(eventLogEntry(11L, ""));
            }
            long index = appender.lastIndexAppended();

            ChronicleEventLogTailer tailer = new ChronicleEventLogTailer(queue.createTailer());
            MatchingEvent event = tailer.poll();
            assertThat(event).isNotNull();
            assertThat(event.orderId()).isEqualTo(11L);
            assertThat(event.streamEventId()).as("no journal identity without a shard").isZero();
            assertThat(tailer.currentPosition()).isEqualTo(index);
        }
    }

    /// ADR 045: a reader of the events after a position; each carries its journal identity; the
    /// tail is the last entry's index, 0 for an empty log.
    @Test
    @DisplayName("chronicle event log tailer after reads the events after a position with their journal identity")
    void chronicleEventLogTailerAfterReadsTheEventsAfterAPositionWithTheirJournalIdentity() {
        Path dir = tmp.resolve("journal");
        try (ChronicleQueue queue = ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build()) {
            ChronicleEventLogTailer empty = ChronicleEventLogTailer.after(
                    ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build(), 0L, 0);
            assertThat(empty.tailPosition()).as("an empty log's tail").isZero();
            assertThat(empty.poll()).isNull();
            empty.close();

            ExcerptAppender appender = queue.createAppender();
            long[] indexes = new long[3];
            for (int i = 0; i < 3; i++) {
                try (DocumentContext dc = appender.writingDocument()) {
                    dc.wire().bytes().write(eventLogEntry(i + 1L, ""));
                }
                indexes[i] = appender.lastIndexAppended();
            }

            ChronicleEventLogTailer reader = ChronicleEventLogTailer.after(
                    ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build(), indexes[0], 0);
            assertThat(reader.tailPosition()).isEqualTo(indexes[2]);
            MatchingEvent second = reader.poll();
            assertThat(second).isNotNull();
            assertThat(second.orderId()).as("read after the first").isEqualTo(2L);
            assertThat(second.streamEventId()).isEqualTo((1L << 48) | indexes[1]);
            assertThat(reader.currentPosition()).isEqualTo(indexes[1]);
            assertThat(reader.poll().orderId()).isEqualTo(3L);
            assertThat(reader.poll()).isNull();
            reader.close();

            ChronicleEventLogTailer fromStart = ChronicleEventLogTailer.after(
                    ChronicleQueue.singleBuilder(dir).rollCycle(LegacyRollCycles.DAILY).build(), 0L, 0);
            assertThat(fromStart.poll().orderId()).isEqualTo(1L);
            fromStart.close();
        }
    }

    @Test
    @DisplayName("book changed codec empty entry is not decoded")
    void bookChangedCodecEmptyEntryIsNotDecoded() {
        assertThat(BookChangedLogCodec.decode(Bytes.allocateElasticOnHeap(), new BookChangedLogRecord())).isFalse();
    }

    @Test
    @DisplayName("book changed codec grows level arrays and bounds checks level access")
    void bookChangedCodecGrowsLevelArraysAndBoundsChecksLevelAccess() {
        int levels = 40;
        Bytes<?> bytes = Bytes.allocateElasticOnHeap();
        bytes.writeInt(3).writeInt(levels).writeInt(0);
        for (int i = 0; i < levels; i++) {
            bytes.writeLong(1_000L - i).writeLong(i + 1L);
        }
        BookChangedLogRecord record = new BookChangedLogRecord();

        assertThat(BookChangedLogCodec.decode(bytes, record)).isTrue();
        assertThat(record.instrumentId()).isEqualTo(3);
        assertThat(record.bidLevelCount()).isEqualTo(levels);
        assertThat(record.bidPrice(levels - 1)).isEqualTo(1_000L - (levels - 1));
        assertThat(record.bidQuantity(levels - 1)).isEqualTo(levels);
        assertThat(record.askLevelCount()).isZero();
        assertThatThrownBy(() -> record.askPrice(0)).isInstanceOf(IndexOutOfBoundsException.class);
        assertThatThrownBy(() -> record.bidQuantity(-1)).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    @DisplayName("book changed codec rejects implausible level counts")
    void bookChangedCodecRejectsImplausibleLevelCounts() {
        Bytes<?> negative = Bytes.allocateElasticOnHeap();
        negative.writeInt(1).writeInt(-1).writeInt(0);
        assertThatThrownBy(() -> BookChangedLogCodec.decode(negative, new BookChangedLogRecord()))
                .isInstanceOf(IllegalStateException.class);

        Bytes<?> huge = Bytes.allocateElasticOnHeap();
        huge.writeInt(1).writeInt(0).writeInt(BookChangedLogCodec.MAX_LEVELS_PER_SIDE + 1);
        assertThatThrownBy(() -> BookChangedLogCodec.decode(huge, new BookChangedLogRecord()))
                .isInstanceOf(IllegalStateException.class);
    }

    /// An entry in the pre-T-0209 layout (no trailing fill id).
    private static Bytes<?> eventLogEntry(final long orderId, final String clOrdId) {
        Bytes<?> bytes = Bytes.allocateElasticOnHeap();
        bytes.writeInt(1).writeLong(orderId).writeInt(2)
                .writeLong(100L).writeLong(10L).writeLong(0L).writeLong(10L)
                .writeLong(7L).writeLong(11L).writeLong(12L);
        bytes.writeUtf8(clOrdId);
        return bytes;
    }

    /// T-0271: an execution's entry ends with its order's instrument, account and side; an entry
    /// written before has none (read as 0).
    @Test
    @DisplayName("event log codec reads the trailing attribution when the entry has it")
    void eventLogCodecReadsTheTrailingAttributionWhenTheEntryHasIt() {
        MutableMatchingEvent withIt = new MutableMatchingEvent();
        Bytes<?> entry = eventLogEntry(5L, "ORD-1");
        entry.writeLong(9L);
        entry.writeByte((byte) 0);
        entry.writeByte((byte) 0);
        entry.writeInt(3);
        entry.writeInt(44);
        entry.writeByte((byte) 2);
        assertThat(EventLogRecordCodec.decode(entry, withIt)).isTrue();
        assertThat(withIt.instrumentId()).isEqualTo(3);
        assertThat(withIt.accountId()).isEqualTo(44);
        assertThat(withIt.side()).isEqualTo(2);
        assertThat(entry.readRemaining()).isZero();

        MutableMatchingEvent older = new MutableMatchingEvent();
        Bytes<?> old = eventLogEntry(5L, "ORD-1");
        old.writeLong(9L);
        old.writeByte((byte) 0);
        old.writeByte((byte) 0);
        assertThat(EventLogRecordCodec.decode(old, older)).isTrue();
        assertThat(older.instrumentId()).isZero();
        assertThat(older.accountId()).isZero();
        assertThat(older.side()).isZero();
    }

    /// T-0387: a fill made by the cancel/replace being applied ends with a marker; an entry written
    /// before has none (read as not marked).
    @Test
    @DisplayName("event log codec reads the trailing replace-fill marker when the entry has it")
    void eventLogCodecReadsTheTrailingReplaceFillMarkerWhenTheEntryHasIt() {
        for (final int marker : new int[] {1, 0}) {
            MutableMatchingEvent event = new MutableMatchingEvent();
            Bytes<?> entry = eventLogEntry(5L, "");
            entry.writeLong(9L);
            entry.writeByte((byte) 0);
            entry.writeByte((byte) 0);
            entry.writeInt(3);
            entry.writeInt(44);
            entry.writeByte((byte) 1);
            entry.writeByte((byte) marker);
            assertThat(EventLogRecordCodec.decode(entry, event)).isTrue();
            assertThat(event.isReplaceFill()).as("marker %d", marker).isEqualTo(marker == 1);
            assertThat(event.side()).isEqualTo(1);
            assertThat(entry.readRemaining()).isZero();
        }

        MutableMatchingEvent older = new MutableMatchingEvent();
        Bytes<?> old = eventLogEntry(5L, "");
        old.writeLong(9L);
        old.writeByte((byte) 0);
        old.writeByte((byte) 0);
        old.writeInt(3);
        old.writeInt(44);
        old.writeByte((byte) 1);
        assertThat(EventLogRecordCodec.decode(old, older)).isTrue();
        assertThat(older.isReplaceFill()).isFalse();
    }
}
