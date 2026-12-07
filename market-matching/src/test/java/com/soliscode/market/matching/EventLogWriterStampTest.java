/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.matching;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.openhft.chronicle.bytes.Bytes;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.wire.DocumentContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.features.ExecInstFlags;
import com.soliscode.market.transport.chronicle.EventLogRecordCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0404 — [EventLogWriter]'s stamp: each record says which command wrote it and its index within
/// the command, only on the stamping thread and only while not paused; the tail reads back; a
/// recovered command's records already in the log are not written again.
@Tag("unit")
class EventLogWriterStampTest {

    private EventLogWriter writer;

    @BeforeEach
    void setUp(final @TempDir Path dir) {
        writer = new EventLogWriter(dir.resolve("events").toString());
    }

    @AfterEach
    void tearDown() {
        writer.close();
    }

    @Test
    @DisplayName("records between begin and end are counted under the command, from index 0")
    void recordsBetweenBeginAndEndAreCounted() {
        writer.append(fill(1, 10)); // before any command
        writer.begin(7L);
        writer.append(fill(1, 11));
        writer.append(fill(2, 12));
        writer.end();
        writer.append(fill(3, 13)); // after it

        assertThat(stamps()).containsExactly(new long[] {0, -1}, new long[] {7, 0}, new long[] {7, 1},
                new long[] {0, -1});
    }

    @Test
    @DisplayName("paused records are not counted and do not take an index")
    void pausedRecordsAreNotCounted() {
        writer.begin(3L);
        writer.append(fill(1, 1));
        writer.pause();
        writer.append(fill(1, 2));
        writer.pause();
        writer.append(fill(1, 3));
        writer.resume();
        writer.append(fill(1, 4));
        writer.resume();
        writer.append(fill(1, 5));
        writer.end();

        assertThat(stamps()).containsExactly(new long[] {3, 0}, new long[] {0, -1}, new long[] {0, -1},
                new long[] {0, -1}, new long[] {3, 1});
    }

    @Test
    @DisplayName("another thread's record during a command is not counted")
    void anotherThreadsRecordIsNotCounted() throws Exception {
        writer.begin(5L);
        Thread admin = new Thread(() -> writer.append(fill(9, 99)));
        admin.start();
        admin.join();
        writer.append(fill(1, 1));
        writer.end();

        assertThat(stamps()).containsExactly(new long[] {0, -1}, new long[] {5, 0});
    }

    @Test
    @DisplayName("forward readers decode a stamped record as before")
    void forwardReadersDecodeAStampedRecordAsBefore() {
        writer.begin(4L);
        writer.append(fill(42, 77));
        writer.end();

        ExcerptTailer tailer = writer.queue().createTailer();
        try (DocumentContext dc = tailer.readingDocument()) {
            MutableMatchingEvent event = new MutableMatchingEvent();
            assertThat(EventLogRecordCodec.decode(dc.wire().bytes(), event)).isTrue();
            assertThat(event.orderId()).isEqualTo(42L);
            assertThat(event.fillId()).isEqualTo(77L);
            assertThat(event.fillQuantity()).isEqualTo(5L);
        }
    }

    @Test
    @DisplayName("T-0606: a fill's ClOrdID, firm and ExecInst flags are written and read back without a String")
    void aFillsOrderIsWrittenAndReadBack() {
        MutableMatchingEvent fill = new MutableMatchingEvent().eventType(1).orderId(42L)
                .execType(ExecType.FILL.wireValue()).fillQuantity(5L).fillId(77L).clOrdId("CL-42")
                .order(9, ExecInstFlags.DNR);
        writer.begin(3L);
        writer.append(fill);
        writer.end();

        ExcerptTailer tailer = writer.queue().createTailer();
        try (DocumentContext dc = tailer.readingDocument()) {
            MutableMatchingEvent event = new MutableMatchingEvent();
            assertThat(EventLogRecordCodec.decode(dc.wire().bytes(), event)).isTrue();
            assertThat(event.clOrdId()).isEqualTo("CL-42");
            assertThat(event.firmId()).isEqualTo(9);
            assertThat(event.execInstFlags()).isEqualTo(ExecInstFlags.DNR);
            assertThat(event.fillId()).isEqualTo(77L);
        }
        assertThat(stamps()).as("the stamp is still read where it was").containsExactly(new long[] {3, 0});
    }

    @Test
    @DisplayName("the tail scan finds the last counted record, passing over uncounted ones")
    void theTailScanFindsTheLastCountedRecord() {
        writer.begin(8L);
        writer.append(fill(1, 1));
        writer.append(fill(2, 2));
        writer.end();
        writer.append(fill(3, 3)); // uncounted: an announcement, best prices

        TailScan scan = writer.scanTail();

        assertThat(scan.kind()).isEqualTo(TailScan.Kind.COUNTED);
        assertThat(scan.seqNo()).isEqualTo(8L);
        assertThat(scan.written()).isEqualTo(2);
        assertThat(scan.last().matches(fill(2, 2))).isTrue();
    }

    @Test
    @DisplayName("the tail scan stops at a fence, which names the last command applied")
    void theTailScanStopsAtAFence() {
        writer.begin(8L);
        writer.append(fill(1, 1));
        writer.end();
        writer.appendFence(12L, MatchingRecoveryCoordinator.RECOVERY_FENCE_MARKER);
        writer.append(fill(3, 3));

        TailScan scan = writer.scanTail();

        assertThat(scan.kind()).isEqualTo(TailScan.Kind.FENCE);
        assertThat(scan.seqNo()).isEqualTo(12L);
    }

    @Test
    @DisplayName("an empty log, or a record written before the stamp, tells nothing")
    void anEmptyLogOrAnOldRecordTellsNothing() {
        assertThat(writer.scanTail().kind()).isEqualTo(TailScan.Kind.UNKNOWN);

        writer.begin(1L);
        writer.append(fill(1, 1));
        writer.end();
        try (DocumentContext dc = writer.queue().createAppender().writingDocument()) {
            Bytes<?> bytes = dc.wire().bytes(); // T-0387's layout: no stamp
            writeT0387Record(bytes, 1);
        }

        assertThat(writer.scanTail().kind()).isEqualTo(TailScan.Kind.UNKNOWN);
    }

    @Test
    @DisplayName("a recovered command's records in the log are dropped and the rest written")
    void aRecoveredCommandsRecordsInTheLogAreDropped() {
        MatchingEventIdentity last = new MatchingEventIdentity();
        last.set(1, 2L, ExecType.PARTIAL_FILL.wireValue(), 2L, 5L, 0L);
        writer.recoverCommand(6L, 2, last);
        writer.begin(6L);
        assertThat(writer.append(fill(1, 1))).isEqualTo(-1L);
        assertThat(writer.append(fill(2, 2))).isEqualTo(-1L);
        writer.append(fill(3, 3));
        writer.end();

        assertThat(writer.endRecoveredCommand()).isEqualTo(EventLogWriter.RecoveredCommand.MATCHED);
        assertThat(stamps()).containsExactly(new long[] {6, 2});
    }

    @Test
    @DisplayName("a recovered command that differs from its last record in the log writes nothing more")
    void aRecoveredCommandThatDiffersWritesNothingMore() {
        MatchingEventIdentity last = new MatchingEventIdentity();
        last.set(1, 99L, ExecType.PARTIAL_FILL.wireValue(), 99L, 5L, 0L);
        writer.recoverCommand(6L, 2, last);
        writer.begin(6L);
        writer.append(fill(1, 1));
        writer.append(fill(2, 2));
        writer.append(fill(3, 3));
        writer.end();

        assertThat(writer.endRecoveredCommand()).isEqualTo(EventLogWriter.RecoveredCommand.DIVERGED);
        assertThat(stamps()).isEmpty();
    }

    @Test
    @DisplayName("a recovered command that makes fewer records than the log holds says so")
    void aRecoveredCommandThatMakesFewerRecordsSaysSo() {
        writer.recoverCommand(6L, 3, new MatchingEventIdentity());
        writer.begin(6L);
        writer.append(fill(1, 1));
        writer.end();

        assertThat(writer.endRecoveredCommand()).isEqualTo(EventLogWriter.RecoveredCommand.FEWER);
        assertThat(stamps()).isEmpty();
    }

    @Test
    @DisplayName("a record left half written by a stop is not seen: the scan finds the last complete one")
    void aHalfWrittenRecordIsNotSeen(final @TempDir Path dir) {
        String path = dir.resolve("half").toString();
        try (EventLogWriter stopped = new EventLogWriter(path)) {
            stopped.begin(5L);
            stopped.append(fill(7, 11));
            stopped.append(fill(7, 12));
            DocumentContext open = stopped.queue().createAppender().writingDocument();
            open.wire().bytes().writeInt(1).writeLong(7L).writeInt(1); // the process stops here
            try (EventLogWriter recovering = new EventLogWriter(path)) {
                TailScan scan = recovering.scanTail();

                assertThat(scan.kind()).isEqualTo(TailScan.Kind.COUNTED);
                assertThat(scan.seqNo()).isEqualTo(5L);
                assertThat(scan.written()).isEqualTo(2);
            }
            open.rollbackOnClose();
            open.close();
        }
    }

    /// A record in T-0387's layout (the last before the stamp): its 20 trailing bytes after the
    /// ClOrdID are fewer than the 32 a stamped record has.
    static void writeT0387Record(final Bytes<?> bytes, final int eventType) {
        bytes.writeInt(eventType);
        bytes.writeLong(0L); // orderId
        bytes.writeInt(0); // execType
        for (int i = 0; i < 7; i++) {
            bytes.writeLong(0L); // fillPrice .. executionTimestampNs
        }
        bytes.writeUtf8("");
        bytes.writeLong(0L); // fillId
        bytes.writeByte((byte) 0).writeByte((byte) 0); // refusal
        bytes.writeInt(0).writeInt(0).writeByte((byte) 0); // instrumentId, accountId, side
        bytes.writeByte((byte) 0); // replaceFill
    }

    private static MutableMatchingEvent fill(final long orderId, final long fillId) {
        MutableMatchingEvent event = new MutableMatchingEvent();
        event.eventType(1).orderId(orderId).execType(ExecType.PARTIAL_FILL.wireValue())
                .fillQuantity(5L).fillId(fillId).clOrdId("");
        return event;
    }

    /// Each record's stamp: command seqNo and index.
    private List<long[]> stamps() {
        List<long[]> stamps = new ArrayList<>();
        ExcerptTailer tailer = writer.queue().createTailer();
        while (true) {
            try (DocumentContext dc = tailer.readingDocument()) {
                if (!dc.isPresent()) {
                    return stamps;
                }
                Bytes<?> bytes = dc.wire().bytes();
                bytes.readSkip(2L * Integer.BYTES + 8L * Long.BYTES);
                bytes.readUtf8();
                bytes.readSkip(Long.BYTES + 12L);
                stamps.add(new long[] {bytes.readLong(), bytes.readInt()});
            }
        }
    }
}
