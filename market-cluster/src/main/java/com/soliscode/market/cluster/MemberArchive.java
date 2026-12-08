/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.Image;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.client.ArchiveException;
import io.aeron.cluster.RecordingLog;
import io.aeron.cluster.codecs.MessageHeaderDecoder;
import io.aeron.cluster.codecs.SnapshotMark;
import io.aeron.cluster.codecs.SnapshotMarkerDecoder;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.FrameDescriptor;
import io.aeron.logbuffer.Header;

/// T-0533 (ADR 041, "The output on disk") — what a member's recorder reads from the member's own
/// archive and cluster directory, outside the service: the service's snapshots with their record
/// numbers, the log's recording, and stretches of any recording, replayed with a start and a
/// length.
///
/// Thread safety: one thread, the member's recorder. It has an archive client and an Aeron client
/// of its own.
final class MemberArchive {

    /// The replay channel: the member's own media driver.
    static final String REPLAY_CHANNEL = "aeron:ipc";
    /// The stream of this class's replays.
    static final int REPLAY_STREAM_ID = 4201;

    private static final Logger LOG = LoggerFactory.getLogger(MemberArchive.class);
    private static final int FRAGMENT_LIMIT = 64;
    private static final long REPLAY_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(30);
    /// T-0539: how long a reader that is not the member waits after a replay that ended early.
    private static final long CLIENT_EARLY_END_PAUSE_NANOS = 100_000_000L;
    private static final int SNAPSHOT_HEAD_LENGTH = 32;
    private static final int SNAPSHOT_RECORD_NUMBER_OFFSET = 16;

    private final Aeron aeron;
    private final AeronArchive archive;
    private final File clusterDir;
    private final File archiveDir;
    private final BooleanSupplier stopped;
    /// Where the archive replays to this reader: the member's own IPC, or a reader's channel.
    private final String replayChannel;
    private final int replayStreamId;
    private final Map<Long, Long> snapshotRecordNumbers = new HashMap<>();

    /// A snapshot of the service.
    ///
    /// @param recordingId its recording in the archive
    /// @param logPosition the log position at which it was taken
    /// @param recordNumber the number of the service's last output record at that point
    record Snapshot(long recordingId, long logPosition, long recordNumber) {
    }

    /// A recording, as the archive's catalog describes it.
    ///
    /// @param recordingId its id
    /// @param startPosition where it starts
    /// @param stopPosition where it stops, or [AeronArchive#NULL_POSITION] while it is written
    /// @param initialTermId its stream's initial term id
    /// @param segmentLength the length of a segment file
    /// @param termLength the stream's term length
    /// @param mtuLength the stream's MTU
    /// @param sessionId the stream's session id
    /// @param channel its channel, as the archive keeps it
    record Recording(long recordingId, long startPosition, long stopPosition, int initialTermId, int segmentLength,
            int termLength, int mtuLength, int sessionId, String channel) {
    }

    /// Receives the fragments of a replay.
    @FunctionalInterface
    interface Fragments {

        /// One message of the recording, assembled if it was fragmented.
        ///
        /// @param buffer the message
        /// @param offset where it starts
        /// @param length its length
        /// @param header the header of its last fragment: its position is where the message ends
        /// @return `false` to stop the replay here
        boolean onMessage(DirectBuffer buffer, int offset, int length, Header header);
    }

    /// How long to wait after a replay that the archive ended early; 0 for the member's own reader.
    private long earlyEndPauseNanos;
    /// Whether a subscription is added before a replay is asked for, and kept: a reader over UDP.
    private boolean subscribesFirst;
    private @Nullable Subscription clientSubscription;

    /// Creates the reader.
    ///
    /// @param aeronArg the recorder's Aeron client, on the member's media driver
    /// @param archiveArg the recorder's client of the member's archive
    /// @param clusterDirArg the member's cluster directory (its recording log)
    /// @param archiveDirArg the member's archive directory (its segment files and catalog)
    /// @param stoppedArg whether the recorder is stopping: a replay in progress is given up
    MemberArchive(final Aeron aeronArg, final AeronArchive archiveArg, final File clusterDirArg,
            final File archiveDirArg, final BooleanSupplier stoppedArg) {
        this(aeronArg, archiveArg, clusterDirArg, archiveDirArg, stoppedArg, REPLAY_CHANNEL, REPLAY_STREAM_ID);
    }

    private MemberArchive(final Aeron aeronArg, final AeronArchive archiveArg, final File clusterDirArg,
            final File archiveDirArg, final BooleanSupplier stoppedArg, final String replayChannelArg,
            final int replayStreamIdArg) {
        this.replayChannel = replayChannelArg;
        this.replayStreamId = replayStreamIdArg;
        this.aeron = aeronArg;
        this.archive = archiveArg;
        this.clusterDir = clusterDirArg;
        this.archiveDir = archiveDirArg;
        this.stopped = stoppedArg;
    }

    /// T-0520: a reader of a member's archive that is not the member's recorder (a reader of client
    /// blocks). It replays and describes recordings; it has no cluster or archive directory, so the
    /// log's recording, the snapshots and the forcing of files are not for it.
    ///
    /// @param aeron the reader's Aeron client
    /// @param archive the reader's client of the member's archive
    /// @param replayChannel the channel on which the archive replays to the reader: the reader may
    ///        be on another media driver than the member, which the member's IPC does not reach
    /// @param replayStreamId its stream
    /// @return the reader
    static MemberArchive ofClient(final Aeron aeron, final AeronArchive archive, final String replayChannel,
            final int replayStreamId) {
        File none = new File("");
        MemberArchive reader = new MemberArchive(aeron, archive, none, none, () -> false, replayChannel,
                replayStreamId);
        reader.earlyEndPauseNanos = CLIENT_EARLY_END_PAUSE_NANOS;
        reader.subscribesFirst = true;
        return reader;
    }

    /// The archive client.
    ///
    /// @return the client
    AeronArchive archive() {
        return archive;
    }

    /// The recording of the cluster's log in this member's archive.
    ///
    /// @return the recording, or `null` if the member has no log yet
    @Nullable Recording log() {
        long id;
        try (RecordingLog recordingLog = new RecordingLog(clusterDir, false)) {
            id = recordingLog.findLastTermRecordingId();
        }
        return id == Aeron.NULL_VALUE ? null : describe(id);
    }

    /// The service's valid snapshots, oldest first, each with its record number.
    ///
    /// @return the snapshots
    List<Snapshot> snapshots() {
        List<RecordingLog.Entry> entries;
        try (RecordingLog recordingLog = new RecordingLog(clusterDir, false)) {
            entries = new ArrayList<>(recordingLog.entries());
        }
        List<Snapshot> snapshots = new ArrayList<>();
        for (final RecordingLog.Entry entry : entries) {
            if (entry.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && entry.isValid && entry.serviceId == 0) {
                snapshots.add(new Snapshot(entry.recordingId, entry.logPosition, recordNumber(entry.recordingId)));
            }
        }
        snapshots.sort(Comparator.comparingLong(Snapshot::logPosition));
        return snapshots;
    }

    private long recordNumber(final long recordingId) {
        Long known = snapshotRecordNumbers.get(recordingId);
        if (known != null) {
            return known;
        }
        byte[] head = readSnapshot(recordingId, SNAPSHOT_HEAD_LENGTH);
        long number = new UnsafeBuffer(head).getLong(SNAPSHOT_RECORD_NUMBER_OFFSET);
        snapshotRecordNumbers.put(recordingId, number);
        return number;
    }

    /// Reads the state that the service wrote into a snapshot ([MatchingClusteredService#snapshotState]),
    /// past the cluster's own part of the snapshot.
    ///
    /// @param recordingId the snapshot's recording
    /// @return the state
    byte[] readSnapshot(final long recordingId) {
        return readSnapshot(recordingId, Integer.MAX_VALUE);
    }

    private byte[] readSnapshot(final long recordingId, final int atMost) {
        Recording recording = describe(recordingId);
        if (recording.stopPosition() == AeronArchive.NULL_POSITION) {
            throw new IllegalStateException("snapshot recording " + recordingId + " is still being written");
        }
        SnapshotState state = new SnapshotState(atMost);
        replay(recording.recordingId(), recording.startPosition(), recording.stopPosition(), state);
        return state.bytes(recordingId);
    }

    /// Describes a recording.
    ///
    /// @param recordingId its id
    /// @return the description
    /// @throws IllegalStateException if the archive has no such recording
    Recording describe(final long recordingId) {
        List<Recording> found = new ArrayList<>(1);
        archive.listRecording(recordingId, (controlSessionId, correlationId, id, startTimestamp, stopTimestamp,
                startPosition, stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId,
                streamId, strippedChannel, originalChannel, sourceIdentity) -> found.add(new Recording(id,
                        startPosition, stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength,
                        sessionId, strippedChannel)));
        if (found.isEmpty()) {
            throw new IllegalStateException("the archive has no recording " + recordingId);
        }
        return found.get(0);
    }

    /// The recordings of a stream whose channel holds a text.
    ///
    /// @param channelFragment the text
    /// @param streamId the stream
    /// @return the recordings
    List<Recording> find(final String channelFragment, final int streamId) {
        List<Recording> found = new ArrayList<>();
        archive.listRecordingsForUri(0L, Integer.MAX_VALUE, channelFragment, streamId, (controlSessionId,
                correlationId, id, startTimestamp, stopTimestamp, startPosition, stopPosition, initialTermId,
                segmentFileLength, termBufferLength, mtuLength, sessionId, stream, strippedChannel, originalChannel,
                sourceIdentity) -> found.add(new Recording(id, startPosition, stopPosition, initialTermId,
                        segmentFileLength, termBufferLength, mtuLength, sessionId, strippedChannel)));
        return found;
    }

    /// Replays a stretch of a recording: every message that ends after `from` and at or before `to`.
    /// The replay has a start and a length, so nothing past `to` is delivered, whatever the
    /// recording holds there. A replay that the archive ends early (the consensus module stops the
    /// replays of the log at an election) is asked for again from where it stopped.
    ///
    /// @param recordingId the recording
    /// @param from where to start: the end of a message, or the start of a term
    /// @param to where to stop: the end of a message, or of the term padding after one
    /// @param handler receives the messages; what it throws is thrown from here, and nothing more is
    ///        delivered
    /// @return the position reached: `to`, or the end of the message at which `handler` stopped
    long replay(final long recordingId, final long from, final long to, final Fragments handler) {
        long position = from;
        long deadline = System.nanoTime() + REPLAY_TIMEOUT_NANOS;
        Assembler assembler = new Assembler(handler);
        while (position < to && !assembler.halted) {
            long before = position;
            position = replayOnce(recordingId, position, to, assembler);
            pauseAfterEarlyEnd(position < to && !assembler.halted);
            if (position > before) {
                deadline = System.nanoTime() + REPLAY_TIMEOUT_NANOS;
            } else if (System.nanoTime() - deadline > 0) {
                throw new IllegalStateException("recording " + recordingId + " cannot be replayed from " + position
                        + " to " + to);
            } else {
                pause();
            }
        }
        return position;
    }

    /// T-0539: the archive ended a replay early. A follower in an election stops the replays of its
    /// log and then truncates it, which the archive refuses while a replay is active: a reader that
    /// is not the member waits before it asks again.
    private void pauseAfterEarlyEnd(final boolean endedEarly) {
        if (endedEarly && earlyEndPauseNanos > 0L) {
            LockSupport.parkNanos(earlyEndPauseNanos);
        }
    }

    private long replayOnce(final long recordingId, final long from, final long to, final Assembler assembler) {
        // T-0539: a reader on another host subscribes before it asks for the replay, once, and keeps
        // the subscription. A subscription added after the replay had started missed the replay's
        // first set-up frame over UDP and waited for the next, a tenth of a second later: a reader
        // that follows a shard could then read its log only a few times a second. A subscription
        // added and closed for each replay was measured too, and cost milliseconds at p99 on the
        // order path of the benchmark (`performance-targets.md`, "A replica's reads"). With one kept
        // open, an ended replay's image lingers on the reader's media driver for the driver's image
        // liveness timeout.
        Subscription kept = keptSubscription();
        long replaySession = archive.startReplay(recordingId, from, to - from, replayChannel, replayStreamId);
        assembler.position = from;
        Subscription subscription = kept != null ? kept
                : aeron.addSubscription(ChannelUri.addSessionId(replayChannel, (int) replaySession), replayStreamId);
        try {
            Image image = awaitImage(subscription, (int) replaySession);
            if (image != null) {
                drain(image, to, assembler);
            }
        } finally {
            if (assembler.position < to) {
                stopReplayQuietly(replaySession);
            }
            if (kept == null) {
                CloseHelper.quietClose(subscription);
            }
        }
        return assembler.position;
    }

    /// The subscription that a reader on another host keeps for all its replays: the stream is
    /// this reader's own, its replays come one after another, and each is found by its session.
    private @Nullable Subscription keptSubscription() {
        if (!subscribesFirst) {
            return null;
        }
        Subscription kept = clientSubscription;
        if (kept == null) {
            kept = aeron.addSubscription(replayChannel, replayStreamId);
            clientSubscription = kept;
        }
        return kept;
    }

    /// Closes what a reader on another host keeps open. The member's own reader keeps nothing.
    void close() {
        CloseHelper.quietClose(clientSubscription);
        clientSubscription = null;
    }

    /// Reads a replay's image up to `to`, or until the handler stops it or the archive ends it.
    private void drain(final Image image, final long to, final Assembler assembler) {
        while (assembler.position < to && !assembler.halted) {
            int fragments = image.poll(assembler, FRAGMENT_LIMIT);
            assembler.rethrow();
            if (!assembler.halted && image.position() >= to) {
                // The whole stretch is read. What follows the last message is term padding, which
                // the image passes over without a call: there is no message to wait for.
                assembler.position = to;
            } else if (fragments == 0) {
                checkStopped();
                if (image.isClosed() || image.isEndOfStream()) {
                    return; // ended early: the caller asks again from here
                }
                Thread.onSpinWait();
            }
        }
    }

    /// Waits for a replay's image.
    ///
    /// @return the image, or `null` if it did not come in time: the caller asks for the replay again
    private @Nullable Image awaitImage(final Subscription subscription, final int replaySession) {
        long deadline = System.nanoTime() + REPLAY_TIMEOUT_NANOS;
        Image image = subscription.imageBySessionId(replaySession);
        while (image == null && System.nanoTime() - deadline < 0) {
            checkStopped();
            Thread.onSpinWait();
            image = subscription.imageBySessionId(replaySession);
        }
        return image;
    }

    private void stopReplayQuietly(final long replaySession) {
        try {
            archive.stopReplay(replaySession);
        } catch (final ArchiveException e) {
            LOG.debug("Replay {} had ended by itself: {}", replaySession, e.getMessage());
        }
    }

    private void checkStopped() {
        if (stopped.getAsBoolean()) {
            throw new RecorderStoppedException();
        }
    }

    private static void pause() {
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
    }

    /// Forces to disk the segment files of a recording that hold positions from `from` to `to`.
    ///
    /// @param recording the recording
    /// @param from the first position
    /// @param to the last position
    void forceSegments(final Recording recording, final long from, final long to) {
        long base = AeronArchive.segmentFileBasePosition(recording.startPosition(), Math.max(from,
                recording.startPosition()), recording.termLength(), recording.segmentLength());
        for (long segment = base; segment <= to; segment += recording.segmentLength()) {
            force(archiveDir.toPath().resolve(recording.recordingId() + "-" + segment + ".rec"));
        }
    }

    /// Forces to disk what names the archive's recordings and the cluster's snapshots: the
    /// cluster's recording log, the archive's catalog, and the archive's directory.
    void forceNames() {
        force(clusterDir.toPath().resolve(RecordingLog.RECORDING_LOG_FILE_NAME));
        force(archiveDir.toPath().resolve("archive.catalog"));
        force(archiveDir.toPath());
    }

    private static void force(final Path path) {
        if (!Files.exists(path)) {
            return;
        }
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (final IOException e) {
            throw new UncheckedIOException("cannot force " + path + " to disk", e);
        }
    }

    /// Collects the service's state from a snapshot's recording: the cluster writes its own
    /// messages first, up to the marker that ends them, and the service's header and state follow.
    private static final class SnapshotState implements Fragments {
        private final MessageHeaderDecoder messageHeader = new MessageHeaderDecoder();
        private final SnapshotMarkerDecoder marker = new SnapshotMarkerDecoder();
        private final ShardService.SnapshotAssembler state =
                new ShardService.SnapshotAssembler();
        private final int atMost;
        private boolean serviceState;

        SnapshotState(final int atMostArg) {
            this.atMost = atMostArg;
        }

        @Override
        public boolean onMessage(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            if (serviceState) {
                state.onFragment(buffer, offset, length, header);
                return !state.complete() && state.filled() < atMost;
            }
            messageHeader.wrap(buffer, offset);
            if (messageHeader.schemaId() == MessageHeaderDecoder.SCHEMA_ID
                    && messageHeader.templateId() == SnapshotMarkerDecoder.TEMPLATE_ID) {
                marker.wrap(buffer, offset + MessageHeaderDecoder.ENCODED_LENGTH, messageHeader.blockLength(),
                        messageHeader.version());
                serviceState = marker.mark() == SnapshotMark.END;
            }
            return true;
        }

        byte[] bytes(final long recordingId) {
            if (!serviceState || state.filled() == 0) {
                throw new IllegalStateException("recording " + recordingId + " holds no state of the service");
            }
            return state.bytes();
        }
    }

    /// Puts a fragmented message together, as the cluster's own log reader does: the message is
    /// delivered with the header of its last fragment.
    private static final class Assembler implements FragmentHandler {
        private final Fragments handler;
        private final ExpandableArrayBuffer assembled = new ExpandableArrayBuffer();
        private int filled;
        /// T-0614 (ADR 066, section 3): whether a message's first fragment was seen; a replay that starts
        /// inside a message (a scan from a term's start) passes over its other fragments.
        private boolean begun;
        private long position;
        private boolean halted;
        private @Nullable RuntimeException failure;

        Assembler(final Fragments handlerArg) {
            this.handler = handlerArg;
        }

        /// Aeron's `Image.poll` catches what a fragment handler throws and gives it to the client's
        /// error handler, and reads on. So the handler's exception is kept here, nothing more is
        /// delivered, and the replay throws it once the poll returns ([#rethrow]).
        @Override
        public void onFragment(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            if (halted) {
                return;
            }
            try {
                deliver(buffer, offset, length, header);
            } catch (final RuntimeException e) {
                failure = e;
                halted = true;
            }
        }

        void rethrow() {
            RuntimeException thrown = failure;
            if (thrown != null) {
                throw thrown;
            }
        }

        private void deliver(final DirectBuffer buffer, final int offset, final int length, final Header header) {
            byte flags = header.flags();
            if ((flags & FrameDescriptor.UNFRAGMENTED) == FrameDescriptor.UNFRAGMENTED) {
                halted = !handler.onMessage(buffer, offset, length, header);
                position = header.position();
                return;
            }
            if ((flags & FrameDescriptor.BEGIN_FRAG_FLAG) != 0) {
                filled = 0;
                begun = true;
            } else if (!begun) {
                return;
            }
            assembled.putBytes(filled, buffer, offset, length);
            filled += length;
            if ((flags & FrameDescriptor.END_FRAG_FLAG) != 0) {
                halted = !handler.onMessage(assembled, 0, filled, header);
                // Only the end of a whole message is a place to start a replay again.
                position = header.position();
            }
        }
    }

    /// The recorder is stopping: what it was doing is given up.
    static final class RecorderStoppedException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        RecorderStoppedException() {
            super("the recorder is stopping");
        }
    }
}
