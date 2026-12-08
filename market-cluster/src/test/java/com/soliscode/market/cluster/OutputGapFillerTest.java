/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0533 (ADR 041, "Filling a gap") — where a fill starts: the newest snapshot taken before the
/// record that it must make, from whose position the member has the log.
@Tag("unit")
class OutputGapFillerTest {

    private static final MemberArchive.Snapshot OLD = new MemberArchive.Snapshot(11L, 1_000L, 100L);
    private static final MemberArchive.Snapshot MIDDLE = new MemberArchive.Snapshot(12L, 5_000L, 500L);
    private static final MemberArchive.Snapshot NEW = new MemberArchive.Snapshot(13L, 9_000L, 900L);
    private static final List<MemberArchive.Snapshot> SNAPSHOTS = List.of(OLD, MIDDLE, NEW);

    @Test
    @DisplayName("a fill starts from the newest snapshot at or before the record number it is given")
    void aFillStartsFromTheNewestSnapshotBefore() {
        assertThat(OutputGapFiller.base(SNAPSHOTS, 0L, 700L)).isEqualTo(new OutputGapFiller.Base(MIDDLE, 501L));
        assertThat(OutputGapFiller.base(SNAPSHOTS, 0L, 500L)).isEqualTo(new OutputGapFiller.Base(MIDDLE, 501L));
        assertThat(OutputGapFiller.base(SNAPSHOTS, 0L, 499L)).as("a snapshot at the record itself is too late")
                .isEqualTo(new OutputGapFiller.Base(OLD, 101L));
        assertThat(OutputGapFiller.base(SNAPSHOTS, 0L, 5_000L)).isEqualTo(new OutputGapFiller.Base(NEW, 901L));
    }

    @Test
    @DisplayName("with no snapshot before the record, a fill starts from the log's first entry, if the member has it")
    void withNoSnapshotAFillStartsFromTheLogsStart() {
        assertThat(OutputGapFiller.base(SNAPSHOTS, 0L, 50L)).isEqualTo(new OutputGapFiller.Base(null, 1L));
        assertThat(OutputGapFiller.base(List.of(), 0L, 50L)).isEqualTo(new OutputGapFiller.Base(null, 1L));
        assertThat(OutputGapFiller.base(SNAPSHOTS, 2_000L, 50L)).as("the log's start is pruned").isNull();
    }

    @Test
    @DisplayName("a snapshot older than the log that the member keeps is not a base")
    void aSnapshotOlderThanTheKeptLogIsNotABase() {
        // Old snapshots are not removed when the log is pruned: nothing can be made from them.
        assertThat(OutputGapFiller.base(SNAPSHOTS, 5_000L, 700L)).isEqualTo(new OutputGapFiller.Base(MIDDLE, 501L));
        assertThat(OutputGapFiller.base(SNAPSHOTS, 5_001L, 700L)).isNull();
        assertThat(OutputGapFiller.base(SNAPSHOTS, 5_001L, 950L)).isEqualTo(new OutputGapFiller.Base(NEW, 901L));
    }

    @Test
    @DisplayName("a prune keeps the newest snapshot taken before the recording's last record, and the log from it")
    void aPruneKeepsTheSnapshotBeforeTheLastRecord() {
        assertThat(OutputRecorder.pin(SNAPSHOTS, 700L, 0L)).isEqualTo(MIDDLE);
        assertThat(OutputRecorder.pin(SNAPSHOTS, 901L, 0L)).isEqualTo(NEW);
        assertThat(OutputRecorder.pin(SNAPSHOTS, 900L, 0L)).as("a snapshot at the last record does not make it again")
                .isEqualTo(MIDDLE);
        assertThat(OutputRecorder.pin(SNAPSHOTS, 100L, 0L)).as("no snapshot before the record: nothing is pruned")
                .isNull();
        assertThat(OutputRecorder.pin(List.of(), 700L, 0L)).isNull();
        assertThat(OutputRecorder.pin(SNAPSHOTS, 700L, 5_001L)).as("its log is gone already").isNull();
    }

    @Test
    @DisplayName("T-0520: a prune keeps the segment that holds the last byte of the first record's entry")
    void aPruneKeepsTheFirstRecordsEntry() {
        long segment = 1L << 20;
        assertThat(OutputRecorder.keepFrom(10 * segment, 3 * segment + 512, 0L)).as("the entry, not the snapshot")
                .isEqualTo(3 * segment + 511);
        assertThat(OutputRecorder.keepFrom(10 * segment, 3 * segment, 0L))
                .as("an entry that ends where a segment ends is in the segment before").isEqualTo(3 * segment - 1);
        assertThat(io.aeron.archive.client.AeronArchive.segmentFileBasePosition(0L,
                OutputRecorder.keepFrom(10 * segment, 3 * segment, 0L), (int) segment, (int) segment))
                .isEqualTo(2 * segment);
        assertThat(OutputRecorder.keepFrom(2 * segment, 9 * segment, 0L)).as("the snapshot, when it is older")
                .isEqualTo(2 * segment);
        assertThat(OutputRecorder.keepFrom(10 * segment, 64L, 4 * segment))
                .as("never before the log's start").isEqualTo(4 * segment);
        assertThat(OutputRecorder.keepFrom(10 * segment, -1L, 4 * segment))
                .as("a first record that could not be read: nothing is pruned").isEqualTo(4 * segment);
    }

    @Test
    @DisplayName("what is a record: this format's version, a known kind, a number, and a length that fits")
    void whatIsARecord() {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.incarnation(0xA1L);
        stream.beginEntry(1L, 100L);
        stream.refreshed(1L);
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH + 8]);
        int length = stream.read(1L, record);
        assertThat(OutputRecording.isRecord(record, 0, length, MatchingEventReader.SHORTEST_BODY)).isTrue();
        assertThat(OutputRecording.isRecord(record, 0, ClusterProtocol.OUT_BODY_OFFSET - 1,
                MatchingEventReader.SHORTEST_BODY)).isFalse();
        assertThat(OutputRecording.isRecord(record, 0, ClusterProtocol.MAX_RECORD_LENGTH + 1,
                MatchingEventReader.SHORTEST_BODY)).isFalse();
        record.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.OUT_REFRESHED); // version 0
        assertThat(OutputRecording.isRecord(record, 0, length, MatchingEventReader.SHORTEST_BODY)).isFalse();
        record.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(0));
        assertThat(OutputRecording.isRecord(record, 0, length, MatchingEventReader.SHORTEST_BODY)).isFalse();
        record.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_ALIVE + 1));
        assertThat(OutputRecording.isRecord(record, 0, length,
                MatchingEventReader.SHORTEST_BODY)).as("kind 11 is not written").isFalse();
        record.putInt(ClusterProtocol.OUT_KIND_OFFSET, 2 << 24 | ClusterProtocol.OUT_REFRESHED);
        assertThat(OutputRecording.isRecord(record, 0, length,
                MatchingEventReader.SHORTEST_BODY)).as("T-0543: a record of format 2, T-0520's").isFalse();
        // T-0520: a suspended order's record is its header alone. T-0543: so are a suspended order's
        // end, a session's logon or logoff, and an alive entry's.
        for (final int kind : new int[] {ClusterProtocol.OUT_SUSPENDED, ClusterProtocol.OUT_SUSPENDED_END,
            ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_ALIVE}) {
            record.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(kind));
            assertThat(OutputRecording.isRecord(record, 0, ClusterProtocol.OUT_BODY_OFFSET,
                    MatchingEventReader.SHORTEST_BODY)).as("kind %d", kind)
                    .isTrue();
        }
        // T-0543: a fence record has its producer and epoch: its header alone is not one.
        record.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_FENCE));
        assertThat(OutputRecording.isRecord(record, 0, ClusterProtocol.OUT_BODY_OFFSET,
                MatchingEventReader.SHORTEST_BODY)).isFalse();
        assertThat(OutputRecording.isRecord(record, 0, ClusterProtocol.OUT_BODY_OFFSET
                + ClusterProtocol.OUT_FENCE_BODY_LENGTH - 1, MatchingEventReader.SHORTEST_BODY)).isFalse();
        assertThat(OutputRecording.isRecord(record, 0, ClusterProtocol.OUT_BODY_OFFSET
                + ClusterProtocol.OUT_FENCE_BODY_LENGTH, MatchingEventReader.SHORTEST_BODY)).isTrue();
        record.putInt(ClusterProtocol.OUT_KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.OUT_REFRESHED));
        record.putLong(ClusterProtocol.OUT_EVENT_OFFSET, 0L);
        assertThat(OutputRecording.isRecord(record, 0, length, MatchingEventReader.SHORTEST_BODY)).isFalse();

        // T-0543: the records as the stream writes them.
        OutputStream entries = new OutputStream(16, new MatchingEventWriter());
        entries.incarnation(0xA1L);
        entries.beginEntry(1L, 100L);
        entries.fence(7, 42);
        entries.beginEntry(2L, 200L);
        entries.headerOnly(ClusterProtocol.OUT_SESSION);
        entries.beginEntry(3L, 300L);
        entries.headerOnly(ClusterProtocol.OUT_ALIVE);
        entries.beginEntry(4L, 400L);
        entries.headerOnly(ClusterProtocol.OUT_SUSPENDED_END);
        int[] kinds = {ClusterProtocol.OUT_FENCE, ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_ALIVE,
            ClusterProtocol.OUT_SUSPENDED_END};
        for (int number = 1; number <= 4; number++) {
            int written = entries.read(number, record);
            assertThat(ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)))
                    .isEqualTo(kinds[number - 1]);
            assertThat(written).isEqualTo(ClusterProtocol.OUT_BODY_OFFSET
                    + (number == 1 ? ClusterProtocol.OUT_FENCE_BODY_LENGTH : 0));
            assertThat(OutputRecording.isRecord(record, 0, written,
                    MatchingEventReader.SHORTEST_BODY)).as("record %d", number).isTrue();
        }
        entries.read(1L, record);
        assertThat(record.getInt(ClusterProtocol.OUT_BODY_OFFSET)).as("the fence record's producer").isEqualTo(7);
        assertThat(record.getInt(ClusterProtocol.OUT_BODY_OFFSET + 4)).as("and its epoch").isEqualTo(42);

        // A fork's record with its header only: its parent and restore boundary would be read past its end.
        stream.incarnation(0xB2L);
        stream.beginEntry(2L, 200L);
        stream.incarnationChanged(0xA1L, 2L, 200L, 100L);
        int forkLength = stream.read(2L, record);
        assertThat(OutputRecording.isRecord(record, 0, forkLength, MatchingEventReader.SHORTEST_BODY)).isTrue();
        assertThat(OutputRecording.isRecord(record, 0, ClusterProtocol.OUT_BODY_OFFSET,
                MatchingEventReader.SHORTEST_BODY)).isFalse();
        assertThat(OutputRecording.isRecord(record, 0, forkLength - 1, MatchingEventReader.SHORTEST_BODY)).isFalse();

        assertThat(OutputRecording.firstIncarnation(OutputRecording.channel(0xBEEFL, 65_536))).isEqualTo(0xBEEFL);
        // The stream's MTU is the channel's own, and the longest record fits one frame with its header.
        assertThat(OutputRecording.channel(0xBEEFL, 65_536)).contains("mtu=" + OutputRecording.MTU_LENGTH);
        assertThat(OutputRecording.MTU_LENGTH).isGreaterThanOrEqualTo(ClusterProtocol.MAX_RECORD_LENGTH + 32);
        assertThat(OutputRecording.alias(0xBEEFL)).isEqualTo("market-output-000000000000beef");
        assertThat(OutputRecording.firstIncarnation("aeron:ipc?alias=other")).isZero();
        assertThat(OutputRecording.firstIncarnation("aeron:ipc")).isZero();
        assertThat(OutputRecording.firstIncarnation("aeron:ipc?alias=market-output-xyz")).isZero();
    }

    @Test
    @DisplayName("a new recording starts after the oldest snapshot from whose position the member has the log")
    void aNewRecordingStartsAfterTheOldestUsableSnapshot() {
        assertThat(OutputGapFiller.oldest(SNAPSHOTS, 0L)).as("the whole log: record 1")
                .isEqualTo(new OutputGapFiller.Base(null, 1L));
        // A member seeded with an old snapshot, a later one, and a log that starts between them.
        assertThat(OutputGapFiller.oldest(SNAPSHOTS, 3_000L)).isEqualTo(new OutputGapFiller.Base(MIDDLE, 501L));
        assertThat(OutputGapFiller.oldest(SNAPSHOTS, 1_000L)).isEqualTo(new OutputGapFiller.Base(OLD, 101L));
        assertThat(OutputGapFiller.oldest(SNAPSHOTS, 9_001L)).as("neither a snapshot nor the log's start").isNull();
        assertThat(OutputGapFiller.oldest(List.of(), 1L)).isNull();
    }
}
