/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.net.DatagramSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.market.marketdata.AeronRelayChannel;
import com.soliscode.market.marketdata.RelayMatchingEventConsumer;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.Header;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyByte;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/// Topology C — a late-joining relay replays the primary's recorded market-data stream from its
/// Aeron Archive, then goes on with the live stream, with no gap ([AeronArchiveReplay]); with no
/// recording, or an empty one, it goes to the live stream at once. Runs on a real archiving media
/// driver.
@Tag("integration")
class AeronArchiveReplayTest {

    private static final int LIVE_STREAM = 9101;
    private static final int REPLAY_STREAM = 9102;
    private static final String LIVE = "aeron:ipc";
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);

    @TempDir
    Path dir;

    private ArchivingMediaDriver driver;
    private Aeron aeron;
    private AeronArchive archiveClient;
    private String controlChannel;
    private String replayChannel;
    private final List<Long> sequences = new CopyOnWriteArrayList<>();
    private final List<Integer> bodyLengths = new CopyOnWriteArrayList<>();
    private final RelayMatchingEventConsumer consumer = mock(RelayMatchingEventConsumer.class);
    private final AtomicBoolean replayComplete = new AtomicBoolean();
    private final AtomicBoolean relayReady = new AtomicBoolean();
    private AeronArchiveReplay replay;

    @BeforeEach
    void launch() throws IOException {
        controlChannel = "aeron:udp?endpoint=localhost:" + freeUdpPort();
        replayChannel = "aeron:udp?endpoint=localhost:" + freeUdpPort();
        driver = ArchivingMediaDriver.launch(new MediaDriver.Context()
                        .aeronDirectoryName(CommonContext.generateRandomDirName())
                        .threadingMode(ThreadingMode.SHARED)
                        .dirDeleteOnStart(true)
                        .dirDeleteOnShutdown(true),
                new Archive.Context()
                        .archiveDir(dir.toFile())
                        .threadingMode(ArchiveThreadingMode.SHARED)
                        .controlChannel(controlChannel)
                        .replicationChannel("aeron:udp?endpoint=localhost:0")
                        .recordingEventsEnabled(false)
                        .deleteArchiveOnStart(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.mediaDriver().aeronDirectoryName()));
        archiveClient = AeronArchive.connect(new AeronArchive.Context()
                .aeron(aeron)
                .messageTimeoutNs(TimeUnit.SECONDS.toNanos(30))
                .controlRequestChannel(controlChannel)
                .controlResponseChannel("aeron:udp?endpoint=localhost:0"));
        doAnswer(invocation -> {
            sequences.add(invocation.getArgument(2));
            bodyLengths.add(invocation.getArgument(5));
            return null;
        }).when(consumer).onFrame(anyByte(), anyInt(), anyLong(), any(), anyInt(), anyInt());
        replay = new AeronArchiveReplay(aeron, controlChannel, AeronArchive.Configuration.controlStreamId(), LIVE,
                LIVE_STREAM, replayChannel, REPLAY_STREAM, consumer, replayComplete, relayReady, 64);
    }

    @AfterEach
    void close() {
        replay.destroy();
        archiveClient.close();
        aeron.close();
        driver.close();
    }

    @Test
    @DisplayName("the recorded frames are replayed, then the live ones follow")
    void theRecordedFramesAreReplayedThenTheLiveOnes() {
        try (Publication publication = aeron.addPublication(LIVE, LIVE_STREAM)) {
            long subscription = archiveClient.startRecording(LIVE, LIVE_STREAM, SourceLocation.LOCAL);
            awaitTrue(publication::isConnected, "the recording");
            for (long seq = 1; seq <= 3; seq++) {
                offer(publication, seq, 4);
            }
            long written = publication.position();
            awaitTrue(() -> recordedPosition() >= written, "the frames recorded");
            archiveClient.stopRecording(subscription);
        }
        replay.start();
        awaitTrue(replayComplete::get, "the replay");
        assertThat(relayReady.get()).isTrue();
        assertThat(sequences).containsExactly(1L, 2L, 3L);

        try (Publication live = aeron.addPublication(LIVE, LIVE_STREAM)) {
            awaitTrue(live::isConnected, "the live subscription");
            offer(live, 4, 0);
            awaitTrue(() -> sequences.size() == 4, "the live frame");
        }
        assertThat(sequences).containsExactly(1L, 2L, 3L, 4L);
        assertThat(bodyLengths).containsExactly(4, 4, 4, 0);
    }

    @Test
    @DisplayName("with no recording the relay goes to the live stream at once")
    void withNoRecordingTheRelayGoesLive() {
        replay.start();
        awaitTrue(replayComplete::get, "the replay skipped");
        assertThat(relayReady.get()).isTrue();
        try (Publication live = aeron.addPublication(LIVE, LIVE_STREAM)) {
            awaitTrue(live::isConnected, "the live subscription");
            offer(live, 9, 2);
            awaitTrue(() -> sequences.contains(9L), "the live frame");
        }
    }

    @Test
    @DisplayName("with an empty recording the relay goes to the live stream at once")
    void withAnEmptyRecordingTheRelayGoesLive() {
        try (Publication publication = aeron.addPublication(LIVE, LIVE_STREAM)) {
            archiveClient.startRecording(LIVE, LIVE_STREAM, SourceLocation.LOCAL);
            awaitTrue(publication::isConnected, "the recording");
            awaitTrue(() -> recordingId() != Aeron.NULL_VALUE, "the recording listed");
            replay.start();
            awaitTrue(replayComplete::get, "the replay skipped");
        }
        assertThat(sequences).isEmpty();
    }

    @Test
    @DisplayName("a frame too short for its header, or whose body is too long, is not dispatched")
    void aMalformedFrameIsNotDispatched() {
        UnsafeBuffer frame = new UnsafeBuffer(new byte[256]);
        Header header = mock(Header.class);
        replay.handleFragment(frame, 0, AeronRelayChannel.FRAME_HEADER_BYTES - 1, header);
        frame(frame, 5, 65);
        replay.handleFragment(frame, 0, AeronRelayChannel.FRAME_HEADER_BYTES + 65, header);
        frame(frame, 6, -1);
        replay.handleFragment(frame, 0, AeronRelayChannel.FRAME_HEADER_BYTES, header);
        assertThat(sequences).isEmpty();

        frame(frame, 7, 64);
        replay.handleFragment(frame, 0, AeronRelayChannel.FRAME_HEADER_BYTES + 64, header);
        assertThat(sequences).containsExactly(7L);
        assertThat(bodyLengths).containsExactly(64);
    }

    private long recordingId() {
        long[] id = {Aeron.NULL_VALUE};
        archiveClient.listRecordingsForUri(0, Integer.MAX_VALUE, LIVE, LIVE_STREAM,
                (controlSessionId, correlationId, recordingId, startTimestamp, stopTimestamp, startPosition,
                        stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId,
                        streamId, strippedChannel, originalChannel, sourceIdentity) -> id[0] = recordingId);
        return id[0];
    }

    private long recordedPosition() {
        long id = recordingId();
        return id == Aeron.NULL_VALUE ? -1L : archiveClient.getRecordingPosition(id);
    }

    private static void frame(final UnsafeBuffer frame, final long seq, final int bodyLength) {
        frame.putByte(0, (byte) 1);
        frame.putInt(1, 42);
        frame.putLong(5, seq);
        frame.putInt(13, bodyLength);
    }

    private static void offer(final Publication publication, final long seq, final int bodyLength) {
        UnsafeBuffer frame = new UnsafeBuffer(new byte[AeronRelayChannel.FRAME_HEADER_BYTES + bodyLength]);
        frame(frame, seq, bodyLength);
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (publication.offer(frame) < 0) {
            assertThat(System.nanoTime()).as("offer of frame %d", seq).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
    }

    private static int freeUdpPort() throws IOException {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void awaitTrue(final BooleanSupplier condition, final String what) {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out waiting for %s", what).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
    }
}
