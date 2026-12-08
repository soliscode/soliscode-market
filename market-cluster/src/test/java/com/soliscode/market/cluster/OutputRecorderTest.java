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
import org.jspecify.annotations.Nullable;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0533 (ADR 041, "Old data") — the recorder refuses an output recording of another log, and an
/// archive that holds more than one: nothing is appended, and the member is told to stop.
@Tag("unit")
class OutputRecorderTest {

    private static final String CONTROL = "aeron:ipc?term-length=64k";
    private static final long THIS_LOG = 0x0B0B_0B0BL;
    private static final long OTHER_LOG = 0x0A0A_0A0AL;

    @TempDir
    private Path dir;
    private ArchivingMediaDriver driver;
    private Aeron aeron;
    private AeronArchive archive;
    private AeronArchive.Context archiveClient;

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
        archiveClient = new AeronArchive.Context().controlRequestChannel(CONTROL)
                .controlRequestStreamId(archiveContext.localControlStreamId()).controlResponseChannel(CONTROL)
                .aeronDirectoryName(aeronDir);
        archive = AeronArchive.connect(archiveClient.clone().aeron(aeron).ownsAeronClient(false));
    }

    @AfterEach
    void stop() {
        archive.close();
        aeron.close();
        driver.close();
    }

    @Test
    @DisplayName("an output recording of another log is refused: nothing is appended, and the member is stopped")
    void aRecordingOfAnotherLogIsRefused() {
        long recordingId = record(OTHER_LOG);
        long stop = archive.getStopPosition(recordingId);
        List<String> stopped = new ArrayList<>();

        try (OutputRecorder recorder = recorder(stopped)) {
            recorder.start();
            await(() -> recorder.state() == OutputRecorder.REFUSED);
            assertThat(recorder.refusal()).contains("first incarnation a0a0a0a").contains("b0b0b0b");
            assertThat(recorder.checked()).isFalse();
            await(() -> !stopped.isEmpty());
            assertThat(stopped).containsExactly(recorder.refusal());
        }
        assertThat(archive.getStopPosition(recordingId)).as("nothing was appended").isEqualTo(stop);
    }

    @Test
    @DisplayName("an archive with two output recordings is refused, though one is of this log")
    void twoRecordingsAreRefused() {
        record(OTHER_LOG);
        long own = record(THIS_LOG);
        long stop = archive.getStopPosition(own);
        List<String> stopped = new ArrayList<>();

        try (OutputRecorder recorder = recorder(stopped)) {
            recorder.start();
            await(() -> recorder.state() == OutputRecorder.REFUSED);
            assertThat(recorder.refusal()).contains("2 output recordings");
        }
        assertThat(archive.getStopPosition(own)).isEqualTo(stop);
    }

    @Test
    @DisplayName("what a replay's handler throws is thrown by the replay, and nothing more is delivered")
    void aReplayThrowsWhatItsHandlerThrows() {
        long recordingId = record(THIS_LOG, records(5), 0);
        MemberArchive member = new MemberArchive(aeron, archive, new File(dir.toFile(), "cluster"),
                dir.resolve("archive").toFile(), () -> false);
        long stop = archive.getStopPosition(recordingId);
        List<Long> delivered = new ArrayList<>();

        // Aeron's Image.poll catches a handler's exception and reads on: the replay must not.
        assertThatThrownBy(() -> member.replay(recordingId, 0L, stop, (buffer, offset, length, header) -> {
            long number = buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET);
            if (number == 3L) {
                throw new RecordingRefusedException("record 3 is not this log's");
            }
            delivered.add(number);
            return true;
        })).isInstanceOf(RecordingRefusedException.class).hasMessageContaining("record 3");
        assertThat(delivered).containsExactly(1L, 2L);

        // A handler that stops the replay: the position is the end of the message at which it stopped.
        long[] ends = new long[6];
        member.replay(recordingId, 0L, stop, (buffer, offset, length, header) -> {
            ends[(int) buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET)] = header.position();
            return true;
        });
        assertThat(member.replay(recordingId, 0L, stop, (buffer, offset, length, header) ->
                buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET) < 2L)).isEqualTo(ends[2]);
    }

    @Test
    @DisplayName("a recording that ends with term padding is read to its end, and its last record is found")
    void aRecordingThatEndsWithPaddingIsRead() {
        long recordingId = record(THIS_LOG, records(3), 256);
        MemberArchive member = new MemberArchive(aeron, archive, new File(dir.toFile(), "cluster"),
                dir.resolve("archive").toFile(), () -> false);
        MemberArchive.Recording recording = member.describe(recordingId);

        OutputRecording.End end = OutputRecording.readEnd(member, recording, recording.stopPosition(),
                MatchingEventReader.SHORTEST_BODY);

        assertThat(end).isNotNull();
        assertThat(end.number()).isEqualTo(3L);
        assertThat(end.position()).as("the last record ends before the padding")
                .isLessThan(recording.stopPosition());
        assertThat(member.replay(recordingId, 0L, recording.stopPosition(), (buffer, offset, length, header) -> true))
                .as("the replay does not wait for a message after the padding").isEqualTo(recording.stopPosition());
    }

    @Test
    @DisplayName("T-0543: a recording with a fence, session, alive and suspended-end record is read, and its end found")
    void aRecordingWithTheNewRecordsIsRead() {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.incarnation(THIS_LOG);
        List<byte[]> records = new ArrayList<>();
        stream.beginEntry(1L, 100L);
        stream.incarnationChanged(0L, 1L, 0L, 0L);
        records.add(copy(stream, 1L));
        stream.beginEntry(2L, 200L);
        stream.fence(7, 42);
        records.add(copy(stream, 2L));
        int[] kinds = {ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_SUSPENDED_END, ClusterProtocol.OUT_SESSION,
            ClusterProtocol.OUT_ALIVE};
        for (int i = 0; i < kinds.length; i++) {
            stream.beginEntry(3L + i, (3L + i) * 100L);
            stream.headerOnly(kinds[i]);
            records.add(copy(stream, 3L + i));
        }
        long recordingId = record(THIS_LOG, records, 0);
        MemberArchive member = new MemberArchive(aeron, archive, new File(dir.toFile(), "cluster"),
                dir.resolve("archive").toFile(), () -> false);
        MemberArchive.Recording recording = member.describe(recordingId);

        OutputRecording.End end = OutputRecording.readEnd(member, recording, recording.stopPosition(),
                MatchingEventReader.SHORTEST_BODY);
        assertThat(end).isNotNull();
        assertThat(end.number()).as("the last record, an alive entry's, is a whole record").isEqualTo(6L);
        assertThat(end.position()).isEqualTo(recording.stopPosition());

        List<Integer> delivered = new ArrayList<>();
        List<Long> positions = new ArrayList<>();
        try (OutputRecordingReader reader = OutputRecordingReader.open(archive, "aeron:ipc", 4395, null,
                (place, buffer, offset, length) -> {
                    delivered.add(ClusterProtocol.kindOf(buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET)));
                    positions.add(place.logPosition());
                }, MatchingEventReader.SHORTEST_BODY)) {
            await(() -> {
                reader.poll();
                return delivered.size() >= 6;
            });
        }
        assertThat(delivered).containsExactly(ClusterProtocol.OUT_INCARNATION, ClusterProtocol.OUT_FENCE,
                ClusterProtocol.OUT_SESSION, ClusterProtocol.OUT_SUSPENDED_END, ClusterProtocol.OUT_SESSION,
                ClusterProtocol.OUT_ALIVE);
        assertThat(positions).containsExactly(100L, 200L, 300L, 400L, 500L, 600L);
    }

    @Test
    @DisplayName("a reader that stops at a fork delivers nothing more, and says so at every poll")
    void aReaderThatStopsStaysStopped() {
        // Records 1 to 4 of this log, a fork as record 5 with the restore boundary before record 4's
        // entry, then two records of the new incarnation.
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.incarnation(THIS_LOG);
        List<byte[]> records = new ArrayList<>();
        for (long number = 1; number <= 4; number++) {
            stream.beginEntry(number, number * 100L);
            stream.refreshed(number);
            records.add(copy(stream, number));
        }
        stream.incarnation(0x0C0CL);
        stream.beginEntry(5L, 500L);
        stream.incarnationChanged(THIS_LOG, 5L, 500L, 300L);
        records.add(copy(stream, 5L));
        for (long number = 6; number <= 7; number++) {
            stream.beginEntry(number, number * 100L);
            stream.refreshed(number);
            records.add(copy(stream, number));
        }
        record(THIS_LOG, records, 0);
        List<Long> delivered = new ArrayList<>();

        try (OutputRecordingReader reader = OutputRecordingReader.open(archive, "aeron:ipc", 4390, null,
                (place, buffer, offset, length) -> delivered.add(place.recordNumber()),
                MatchingEventReader.SHORTEST_BODY)) {
            OutputRecordingException stopped = null;
            long deadline = System.nanoTime() + 20_000_000_000L;
            while (stopped == null && System.nanoTime() < deadline) {
                try {
                    reader.poll();
                } catch (final OutputRecordingException e) {
                    stopped = e;
                }
            }
            assertThat(stopped).isNotNull();
            assertThat(stopped.reason()).isEqualTo(OutputRecordingException.Reason.AHEAD_OF_FORK);
            assertThat(delivered).as("the fork's record and what follows are not delivered")
                    .containsExactly(1L, 2L, 3L, 4L);
            for (int i = 0; i < 3; i++) {
                assertThatThrownBy(reader::poll).isSameAs(stopped);
            }
            assertThat(delivered).containsExactly(1L, 2L, 3L, 4L);
            assertThat(reader.scan().delivered()).isEqualTo(4L);
        }
    }

    @Test
    @DisplayName("a reader whose replay does not arrive in time says that the member is unavailable")
    void aReaderWhoseReplayDoesNotArrive() {
        record(THIS_LOG, records(3), 0);
        // With no time allowed, the first poll comes before the archive has set the replay up. If a
        // replay does arrive first, the reader is opened again: the test fails without the time limit.
        OutputRecordingException unavailable = null;
        for (int attempt = 0; attempt < 200 && unavailable == null; attempt++) {
            try (OutputRecordingReader reader = OutputRecordingReader.open(archive, "aeron:ipc", 4391 + attempt,
                    null, (place, buffer, offset, length) -> { }, MatchingEventReader.SHORTEST_BODY, 0L)) {
                reader.poll();
            } catch (final OutputRecordingException e) {
                unavailable = e;
            }
        }
        assertThat(unavailable).isNotNull();
        assertThat(unavailable.reason()).isEqualTo(OutputRecordingException.Reason.UNAVAILABLE);
        assertThat(unavailable).hasMessageContaining("did not arrive");

        // The stop is kept: a replay that arrives later is not read. (Opened again until the first
        // poll is the one that stops, as above.)
        boolean latched = false;
        for (int attempt = 0; attempt < 200 && !latched; attempt++) {
            List<Long> delivered = new ArrayList<>();
            try (OutputRecordingReader reader = OutputRecordingReader.open(archive, "aeron:ipc", 4700 + attempt,
                    null, (place, buffer, offset, length) -> delivered.add(place.recordNumber()),
                            MatchingEventReader.SHORTEST_BODY, 0L)) {
                OutputRecordingException first = stopOf(reader);
                if (first != null) {
                    long until = System.nanoTime() + 300_000_000L;
                    while (System.nanoTime() < until) {
                        assertThatThrownBy(reader::poll).isSameAs(first);
                    }
                    assertThat(delivered).isEmpty();
                    latched = true;
                }
            }
        }
        assertThat(latched).as("a first poll that stopped the reader").isTrue();
    }

    private static @Nullable OutputRecordingException stopOf(final OutputRecordingReader reader) {
        try {
            reader.poll();
            return null;
        } catch (final OutputRecordingException e) {
            return e;
        }
    }

    private static List<byte[]> records(final int count) {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.incarnation(THIS_LOG);
        List<byte[]> records = new ArrayList<>();
        for (long number = 1; number <= count; number++) {
            stream.beginEntry(number, number * 100L);
            stream.refreshed(number);
            records.add(copy(stream, number));
        }
        return records;
    }

    private static byte[] copy(final OutputStream stream, final long number) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        byte[] record = new byte[stream.read(number, buffer)];
        buffer.getBytes(0, record);
        return record;
    }

    private OutputRecorder recorder(final List<String> stopped) {
        MatchingClusteredService service = new MatchingClusteredService(new SpikeVenue(1, 1 << 4), "aeron:ipc",
                ClusterProtocol.OUTPUT_STREAM_ID, 1 << 4);
        service.createVenue();
        service.incarnationForTest(THIS_LOG);
        return new OutputRecorder(new OutputRecorder.Settings(0, driver.mediaDriver().aeronDirectoryName(),
                archiveClient, new File(dir.toFile(), "cluster"), dir.resolve("archive").toFile(), false, 0L,
                0L, 64 * 1024, stopped::add), service);
    }

    /// Makes an output recording of one record, as a member of the log with that first incarnation.
    private long record(final long firstIncarnation) {
        OutputStream stream = new OutputStream(16, new MatchingEventWriter());
        stream.incarnation(firstIncarnation);
        stream.beginEntry(1L, 100L);
        stream.incarnationChanged(0L, 1L, 0L, 0L);
        return record(firstIncarnation, List.of(copy(stream, 1L)), 0);
    }

    /// Makes an output recording of the given records, with term padding after them if asked.
    private long record(final long firstIncarnation, final List<byte[]> records, final int padding) {
        String channel = OutputRecording.channel(firstIncarnation, 64 * 1024);
        long[] recordingId = {-1L};
        try (ExclusivePublication publication = aeron.addExclusivePublication(channel, OutputRecording.STREAM_ID)) {
            archive.startRecording(ChannelUri.addSessionId(channel, publication.sessionId()),
                    OutputRecording.STREAM_ID, SourceLocation.LOCAL, true);
            for (final byte[] record : records) {
                await(() -> publication.offer(new UnsafeBuffer(record), 0, record.length) > 0);
            }
            if (padding > 0) {
                await(() -> publication.appendPadding(padding) > 0);
            }
            await(() -> {
                archive.listRecordingsForUri(0L, 10, OutputRecording.alias(firstIncarnation),
                        OutputRecording.STREAM_ID, (controlSessionId, correlationId, id, startTimestamp,
                                stopTimestamp, startPosition, stopPosition, initialTermId, segmentFileLength,
                                termBufferLength, mtuLength, sessionId, streamId, strippedChannel, originalChannel,
                                sourceIdentity) -> recordingId[0] = id);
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
