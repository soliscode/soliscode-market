/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.ExclusivePublication;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0614 (ADR 066, section 3): the recorder's recovery scan ([OutputRecording#readEnd]) reads records longer
/// than the recording's MTU through the replay's reassembly. A recording whose tail holds only a record's opening
/// fragments (a crash while it was written) has its end at the last whole record before them, where the
/// recording is cut; one whose only bytes are such fragments is a broken tail at the recording's start.
@Tag("unit")
class OutputRecordingTest {

    private static final String CONTROL = "aeron:ipc?term-length=64k";
    private static final long THIS_LOG = 0x0B0B_0B0BL;
    private static final int LONGEST = 32_768;
    private static final RecordShape SHAPE = new RecordShape(Long.BYTES, LONGEST);
    /// Longer than the recording's MTU: three frames.
    private static final int LONG_BODY = 3_000;

    @TempDir
    private Path dir;
    private ArchivingMediaDriver driver;
    private Aeron aeron;
    private AeronArchive archive;

    @BeforeEach
    void start() {
        String aeronDir = dir.resolve("driver").toString();
        Archive.Context archiveContext = new Archive.Context().aeronDirectoryName(aeronDir)
                .archiveDir(dir.resolve("archive").toFile())
                .controlChannel("aeron:udp?endpoint=localhost:0").localControlChannel(CONTROL)
                .replicationChannel("aeron:udp?endpoint=localhost:0").recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED);
        driver = ArchivingMediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(aeronDir)
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true), archiveContext);
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDir));
        archive = AeronArchive.connect(new AeronArchive.Context().controlRequestChannel(CONTROL)
                .controlRequestStreamId(archiveContext.localControlStreamId()).controlResponseChannel(CONTROL)
                .aeronDirectoryName(aeronDir).aeron(aeron).ownsAeronClient(false));
    }

    @AfterEach
    void stop() {
        archive.close();
        aeron.close();
        driver.close();
    }

    @Test
    @DisplayName("records longer than the MTU are read whole, and the last of them is the end")
    void longRecordsAreReadWhole() {
        List<byte[]> records = records(new int[] {100, LONG_BODY, 20_000, LONG_BODY});
        long[] starts = new long[records.size() + 1];
        long recordingId = record(records, starts);
        MemberArchive member = member();
        MemberArchive.Recording recording = member.describe(recordingId);

        OutputRecording.End end = OutputRecording.readEnd(member, recording, recording.stopPosition(), SHAPE);

        assertThat(end).isNotNull();
        assertThat(end.number()).isEqualTo(4L);
        assertThat(end.length()).isEqualTo(records.get(3).length);
        assertThat(end.position()).isEqualTo(recording.stopPosition());
        byte[] last = new byte[end.length()];
        end.record().getBytes(0, last);
        assertThat(last).as("the last record, put together").isEqualTo(records.get(3));
    }

    @Test
    @DisplayName("a tail of only a record's opening fragments is cut at the last whole record")
    void aTailOfOpeningFragmentsIsCut() {
        List<byte[]> records = records(new int[] {100, LONG_BODY, LONG_BODY});
        long[] starts = new long[records.size() + 1];
        long recordingId = record(records, starts);
        // The third record's first frame, then its second: the crash came before its last.
        long torn = starts[2] + 2 * OutputRecording.MTU_LENGTH;
        archive.truncateRecording(recordingId, torn);
        MemberArchive member = member();
        MemberArchive.Recording recording = member.describe(recordingId);
        assertThat(recording.stopPosition()).isEqualTo(torn);

        OutputRecording.End end = OutputRecording.readEnd(member, recording, recording.stopPosition(), SHAPE);

        assertThat(end).isNotNull();
        assertThat(end.number()).as("the last whole record").isEqualTo(2L);
        assertThat(end.position()).as("where it ends, before the opening fragments").isEqualTo(starts[2]);
        byte[] last = new byte[end.length()];
        end.record().getBytes(0, last);
        assertThat(last).isEqualTo(records.get(1));
    }

    @Test
    @DisplayName("a recording whose only bytes are a record's opening fragments is a broken tail at its start")
    void onlyOpeningFragmentsAreABrokenTailAtTheStart() {
        List<byte[]> records = records(new int[] {LONG_BODY});
        long[] starts = new long[records.size() + 1];
        long recordingId = record(records, starts);
        archive.truncateRecording(recordingId, starts[0] + OutputRecording.MTU_LENGTH);
        MemberArchive member = member();
        MemberArchive.Recording recording = member.describe(recordingId);

        OutputRecording.End end = OutputRecording.readEnd(member, recording, recording.stopPosition(), SHAPE);

        assertThat(end).as("a broken tail, not an empty recording").isNotNull();
        assertThat(end.number()).isZero();
        assertThat(end.position()).as("cut at the start").isEqualTo(recording.startPosition());
    }

    private MemberArchive member() {
        return new MemberArchive(aeron, archive, new File(dir.toFile(), "cluster"), dir.resolve("archive").toFile(),
                () -> false);
    }

    /// Records with event bodies of the given lengths, numbered from 1.
    private static List<byte[]> records(final int[] bodies) {
        OutputStream stream = new OutputStream(16, new EventWriter() {
            @Override
            public int write(final Object message, final UnsafeBuffer buffer, final int offset) {
                byte[] body = (byte[]) message;
                buffer.putBytes(offset, body);
                return body.length;
            }

            @Override
            public int maxRecordLength() {
                return LONGEST;
            }
        });
        stream.incarnation(THIS_LOG);
        List<byte[]> records = new ArrayList<>();
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[LONGEST]);
        for (int i = 0; i < bodies.length; i++) {
            long number = i + 1L;
            byte[] body = new byte[bodies[i]];
            for (int b = 0; b < body.length; b++) {
                body[b] = (byte) (b * 7 + number);
            }
            stream.beginEntry(number, number * 100L);
            stream.send(body);
            byte[] record = new byte[stream.read(number, buffer)];
            buffer.getBytes(0, record);
            records.add(record);
        }
        return records;
    }

    /// Makes an output recording of the records; `starts` receives where each one starts, and the end.
    private long record(final List<byte[]> records, final long[] starts) {
        String channel = OutputRecording.channel(THIS_LOG, 256 * 1024);
        long[] recordingId = {-1L};
        try (ExclusivePublication publication = aeron.addExclusivePublication(channel, OutputRecording.STREAM_ID)) {
            archive.startRecording(ChannelUri.addSessionId(channel, publication.sessionId()),
                    OutputRecording.STREAM_ID, SourceLocation.LOCAL, true);
            for (int i = 0; i < records.size(); i++) {
                byte[] record = records.get(i);
                starts[i] = publication.position();
                await(() -> publication.offer(new UnsafeBuffer(record), 0, record.length) > 0);
            }
            starts[records.size()] = publication.position();
            await(() -> {
                archive.listRecordingsForUri(0L, 10, OutputRecording.alias(THIS_LOG), OutputRecording.STREAM_ID,
                        (controlSessionId, correlationId, id, startTimestamp, stopTimestamp, startPosition,
                                stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength,
                                sessionId, streamId, strippedChannel, originalChannel, sourceIdentity) ->
                                recordingId[0] = id);
                return recordingId[0] >= 0 && archive.getRecordingPosition(recordingId[0]) >= publication.position();
            });
        }
        await(() -> archive.getStopPosition(recordingId[0]) != AeronArchive.NULL_POSITION);
        return recordingId[0];
    }

    private static void await(final BooleanSupplier condition) {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }
}
