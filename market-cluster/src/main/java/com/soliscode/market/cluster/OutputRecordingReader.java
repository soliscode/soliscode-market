/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.cluster.OutputRecordingException.Reason;

import io.aeron.ChannelUri;
import io.aeron.Image;
import io.aeron.ImageFragmentAssembler;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.client.ArchiveException;
import io.aeron.logbuffer.FragmentHandler;

/// T-0533 (ADR 041, "Reading by identity") — reads a shard's output from one member's recording of
/// it, by identity: after a given [OutputRecordingScan.Place], or from the recording's first
/// record.
///
/// It finds the recording in the member's archive by its stream and alias, replays it from its
/// start, and follows it as the member writes it. [OutputRecordingScan] holds the rules: how the
/// place is found, what is checked of every record, and when the reader stops (ahead of a fork,
/// behind the recording, not of this log). To find its place the reader reads the recording up to
/// it; there is no index.
///
/// No consumer of the venue uses it yet: the session processes and market data read the leader's
/// live stream as before (T-0513 and T-0524 move them).
///
/// Thread safety: one thread.
public final class OutputRecordingReader implements AutoCloseable {

    private static final int FRAGMENT_LIMIT = 64;
    /// How long the replay's first image may take: past it, the member's archive is taken as gone.
    private static final long IMAGE_TIMEOUT_NANOS = 10_000_000_000L;

    private final AeronArchive archive;
    private final OutputRecordingScan scan;
    private final Subscription subscription;
    private final long replaySession;
    private final long recordingId;
    private final FragmentHandler onFragment;
    private final long imageDeadline;
    private @Nullable Image image;
    private @Nullable RuntimeException stop;
    /// T-0520: set for a reader opened with blocks; the records of a poll wait here for their entries.
    private @Nullable Blocks blocks;
    /// T-0539: the least time between two reads of the log; 0 reads it at every poll that finds records.
    private long logReadIntervalNanos;
    private int maxHeld;
    private long lastLogReadNanos;

    private OutputRecordingReader(final AeronArchive archiveArg, final OutputRecordingScan scanArg,
            final Subscription subscriptionArg, final long replaySessionArg, final long recordingIdArg,
            final long imageTimeoutNanos, final RecordShape shape) {
        this.imageDeadline = System.nanoTime() + imageTimeoutNanos;
        this.archive = archiveArg;
        this.scan = scanArg;
        // T-0614 (ADR 066, section 3): a record longer than the recording's MTU comes in fragments; the
        // assembler hands on whole records (one in a single frame passes through without a copy).
        this.onFragment = new ImageFragmentAssembler((buffer, offset, length, header) -> onRecord(buffer, offset,
                length), shape.longestRecord(), true);
        this.subscription = subscriptionArg;
        this.replaySession = replaySessionArg;
        this.recordingId = recordingIdArg;
    }

    /// Opens a reader on a member's output recording.
    ///
    /// @param archive a client of the member's archive; the reader uses its Aeron client, and does
    ///        not close either
    /// @param replayChannel the channel on which the archive replays to this reader
    /// @param replayStreamId its stream
    /// @param after the place to start after, or `null` to start at the recording's first record
    /// @param handler receives the records
    /// @param shape T-0616, T-0614: the service's records' lengths (the shortest event body, the longest record)
    ///        (a matching shard's is [RecordShape#MATCHING])
    /// @return the reader
    /// @throws OutputRecordingException if the member has no output recording, or more than one, or
    ///         the place is of another log
    public static OutputRecordingReader open(final AeronArchive archive, final String replayChannel,
            final int replayStreamId, final OutputRecordingScan.@Nullable Place after,
            final OutputRecordingScan.Handler handler, final RecordShape shape) {
        return open(archive, replayChannel, replayStreamId, after, handler, shape, IMAGE_TIMEOUT_NANOS);
    }

    /// Receives the records of a reader opened with blocks, each once, in order.
    @FunctionalInterface
    public interface BlockHandler {

        /// One record of the recording, with what the log holds at its position.
        ///
        /// @param place the record's identity
        /// @param buffer the record ([ClusterProtocol]'s output record), valid only during the call
        /// @param offset where it starts
        /// @param length its length
        /// @param entry the record's entry in the log: who sent it and when, and its client block
        void onRecord(OutputRecordingScan.Place place, DirectBuffer buffer, int offset, int length,
                ClientBlockReader.Entry entry);
    }

    /// T-0520: opens a reader that gives, with each record, the client block of the record's entry,
    /// read from the log's recording in the same member's archive (ADR 041, "Reading the block").
    /// The log is read only at the places of records that this reader has found in the recording,
    /// so a place saved before a restore never reads the entry that replaced its own.
    ///
    /// @param archive a client of the member's archive; the reader uses its Aeron client, and does
    ///        not close either
    /// @param replayChannel the channel on which the archive replays the output to this reader, and
    ///        the log
    /// @param replayStreamId the stream of the output's replay
    /// @param logReplayStreamId the stream of the log's replays: another one than the output's
    /// @param logRecordingId the recording of the shard's log in the member's archive
    /// @param after the place to start after, or `null` to start at the recording's first record
    /// @param handler receives the records and their blocks
    /// @param shape T-0616, T-0614: the service's records' lengths (the shortest event body, the longest record)
    ///        (a matching shard's is [RecordShape#MATCHING])
    /// @return the reader; [#poll] also throws [ClientBlockException] when an entry is refused
    /// @throws OutputRecordingException if the member has no output recording, or more than one, or
    ///         the place is of another log
    public static OutputRecordingReader openWithBlocks(final AeronArchive archive, final String replayChannel,
            final int replayStreamId, final int logReplayStreamId, final long logRecordingId,
            final OutputRecordingScan.@Nullable Place after, final BlockHandler handler, final RecordShape shape) {
        Blocks blocks = new Blocks(new ClientBlockReader(MemberArchive.ofClient(archive.context().aeron(), archive,
                replayChannel, logReplayStreamId), logRecordingId), handler);
        OutputRecordingReader reader = open(archive, replayChannel, replayStreamId, after, blocks, shape,
                IMAGE_TIMEOUT_NANOS);
        blocks.scan = reader.scan;
        blocks.last = after;
        reader.blocks = blocks;
        return reader;
    }

    /// T-0539: as [#openWithBlocks(AeronArchive, String, int, int, long, OutputRecordingScan.Place,
    /// BlockHandler, RecordShape)], for a reader that follows the recording as it grows: the records that it
    /// finds are held, and their entries are read in one bounded replay of the log at most once in
    /// each interval, or sooner when many wait (ADR 055, section 3). A replay for each poll would
    /// be thousands a second. The log's recording is the one that the member's archive names
    /// ([LogRecordingMarker]).
    ///
    /// @param archive a client of the member's archive
    /// @param replayChannel the channel of the output's replay and of the log's
    /// @param replayStreamId the stream of the output's replay
    /// @param logReplayStreamId the stream of the log's replays: another one than the output's
    /// @param after the place to start after, or `null` to start at the recording's first record
    /// @param handler receives the records and their blocks
    /// @param logReadIntervalNanos the least time between two reads of the log
    /// @param maxHeld how many records may wait before the log is read whatever the interval
    /// @param shape T-0616, T-0614: the service's records' lengths (the shortest event body, the longest record)
    ///        (a matching shard's is [RecordShape#MATCHING])
    /// @return the reader
    /// @throws OutputRecordingException if the member has no output recording, or more than one,
    ///         names no log recording or several, or the place is of another log
    public static OutputRecordingReader openFollowing(final AeronArchive archive, final String replayChannel,
            final int replayStreamId, final int logReplayStreamId, final OutputRecordingScan.@Nullable Place after,
            final BlockHandler handler, final long logReadIntervalNanos, final int maxHeld, final RecordShape shape) {
        OutputRecordingReader reader = openWithBlocks(archive, replayChannel, replayStreamId, logReplayStreamId,
                LogRecordingMarker.find(archive), after, handler, shape);
        reader.logReadIntervalNanos = logReadIntervalNanos;
        reader.maxHeld = maxHeld;
        reader.lastLogReadNanos = System.nanoTime() - logReadIntervalNanos;
        return reader;
    }

    /// How far the replay has been read: a position of the output recording.
    ///
    /// @return the position, or -1 before the replay has arrived
    public long replayPosition() {
        Image replay = image;
        return replay == null ? -1L : replay.position();
    }

    /// How many records wait for their entries (a reader opened with [#openFollowing]).
    ///
    /// @return the count
    public int held() {
        Blocks waiting = blocks;
        return waiting == null ? 0 : waiting.places.size();
    }

    /// Opens a reader that waits a given time for the replay to arrive (a test makes it short).
    static OutputRecordingReader open(final AeronArchive archive, final String replayChannel,
            final int replayStreamId, final OutputRecordingScan.@Nullable Place after,
            final OutputRecordingScan.Handler handler, final RecordShape shape, final long imageTimeoutNanos) {
        List<long[]> found = new ArrayList<>();
        List<String> channels = new ArrayList<>();
        archive.listRecordingsForUri(0L, Integer.MAX_VALUE, OutputRecording.ALIAS_PREFIX, OutputRecording.STREAM_ID,
                (controlSessionId, correlationId, id, startTimestamp, stopTimestamp, startPosition, stopPosition,
                        initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId, streamId,
                        strippedChannel, originalChannel, sourceIdentity) -> {
                    found.add(new long[] {id, startPosition});
                    channels.add(strippedChannel);
                });
        if (found.size() != 1) {
            throw new OutputRecordingException(Reason.UNAVAILABLE, "the member's archive holds " + found.size()
                    + " output recordings");
        }
        long firstIncarnation = OutputRecording.firstIncarnation(channels.get(0));
        OutputRecordingScan scan = new OutputRecordingScan(firstIncarnation, after, handler, shape);
        long id = found.get(0)[0];
        long session = archive.startReplay(id, found.get(0)[1], AeronArchive.NULL_LENGTH, replayChannel,
                replayStreamId);
        Subscription subscription = archive.context().aeron().addSubscription(
                ChannelUri.addSessionId(replayChannel, (int) session), replayStreamId);
        return new OutputRecordingReader(archive, scan, subscription, session, id, imageTimeoutNanos, shape);
    }

    /// Delivers the records that have arrived.
    ///
    /// @return how many fragments were read
    /// @throws OutputRecordingException if the reader stops: see [OutputRecordingException.Reason].
    ///         A reader that has stopped delivers nothing more, and throws the same at every call
    public int poll() {
        rethrowStop();
        Image replay = image;
        if (replay == null) {
            replay = subscription.imageBySessionId((int) replaySession);
            image = replay;
            if (replay == null) {
                if (System.nanoTime() - imageDeadline > 0) {
                    // Kept, as every stop is: a replay that arrives later is not read.
                    stop = new OutputRecordingException(Reason.UNAVAILABLE, "the replay of output recording "
                            + recordingId + " did not arrive from the member's archive");
                    rethrowStop();
                }
                return 0;
            }
        }
        int fragments = replay.poll(onFragment, FRAGMENT_LIMIT);
        if (logReadIntervalNanos > 0L && fragments == FRAGMENT_LIMIT) {
            fragments += takeArrived(replay);
        }
        deliverWithBlocks();
        rethrowStop();
        if (fragments == 0 && (replay.isClosed() || replay.isEndOfStream())) {
            throw new OutputRecordingException(Reason.UNAVAILABLE, "the member's archive ended the replay of "
                    + "output recording " + recordingId);
        }
        return fragments;
    }

    /// T-0539: a following reader takes all that has arrived, up to what it may hold, before it
    /// reads the log. A read of the log costs a replay's set-up, so one for each 64 records would
    /// not keep up with a shard.
    private int takeArrived(final Image replay) {
        int taken = 0;
        int more = FRAGMENT_LIMIT;
        while (more == FRAGMENT_LIMIT && held() < maxHeld && stop == null) {
            more = replay.poll(onFragment, FRAGMENT_LIMIT);
            taken += more;
        }
        return taken;
    }

    /// Aeron's `Image.poll` catches what a fragment handler throws, gives it to the client's error
    /// handler, and reads on. So a stop is kept here: nothing more is given to the scan, and
    /// [#poll] throws it, at once and at every later call.
    private void onRecord(final DirectBuffer buffer, final int offset, final int length) {
        if (stop != null) {
            return;
        }
        try {
            scan.onRecord(buffer, offset, length);
        } catch (final RuntimeException e) {
            stop = e;
        }
    }

    /// T-0520: reads the entries of the records that this poll found, in one replay of the log, and
    /// delivers them. The records before a stop were found in the recording, and are delivered.
    private void deliverWithBlocks() {
        Blocks waiting = blocks;
        if (waiting == null || waiting.places.isEmpty()) {
            return;
        }
        long now = System.nanoTime();
        if (logReadIntervalNanos > 0L && waiting.places.size() < maxHeld
                && now - lastLogReadNanos < logReadIntervalNanos) {
            return; // T-0539: held until the interval has passed
        }
        lastLogReadNanos = now;
        try {
            waiting.deliver();
        } catch (final RuntimeException e) {
            if (stop == null) {
                stop = e;
            }
        }
    }

    /// The records of one poll, kept until their entries are read from the log.
    private static final class Blocks implements OutputRecordingScan.Handler {
        private final ClientBlockReader reader;
        private final BlockHandler handler;
        private final List<OutputRecordingScan.Place> places = new ArrayList<>();
        private final List<byte[]> records = new ArrayList<>();
        private final List<ClientBlockReader.Entry> entries = new ArrayList<>();
        private @Nullable OutputRecordingScan scan;
        private long from;
        /// The last record given to the handler, or the place that the reader was started after.
        private OutputRecordingScan.@Nullable Place last;
        /// The entry given last, and where it ends in the log: the next poll's records of the same
        /// entry get it again, and the log is read on from its end.
        private ClientBlockReader.@Nullable Entry givenLast;
        private long givenLastPosition;

        Blocks(final ClientBlockReader readerArg, final BlockHandler handlerArg) {
            this.reader = readerArg;
            this.handler = handlerArg;
        }

        @Override
        public void onRecord(final OutputRecordingScan.Place place, final DirectBuffer buffer, final int offset,
                final int length) {
            OutputRecordingScan found = scan;
            if (places.isEmpty() && found != null) {
                // The end of an earlier entry: never the first record's own position, which may be
                // that of a record before the place the consumer resumed from.
                from = found.positionBelow();
            }
            byte[] copy = new byte[length];
            buffer.getBytes(offset, copy);
            places.add(place);
            records.add(copy);
        }

        /// Reads the entries of the records kept, and gives each record with its entry. If an entry
        /// is refused, the records before it are still given, and the refusal is thrown after them.
        void deliver() {
            RuntimeException refused = null;
            try {
                try {
                    readEntries();
                } catch (final ClientBlockException e) {
                    refused = e; // the entries matched before it are in `entries`
                }
                UnsafeBuffer view = new UnsafeBuffer(0, 0);
                for (int i = 0; i < entries.size(); i++) {
                    ClientBlockReader.Entry entry = entries.get(i);
                    byte[] bytes = records.get(i);
                    view.wrap(bytes);
                    handler.onRecord(places.get(i), view, 0, bytes.length, entry);
                    last = places.get(i);
                }
                if (!entries.isEmpty()) {
                    givenLast = entries.get(entries.size() - 1);
                    givenLastPosition = places.get(entries.size() - 1).logPosition();
                }
                if (refused != null) {
                    throw refused;
                }
            } finally {
                places.clear();
                records.clear();
                entries.clear();
            }
        }

        /// Fills `entries` for the records kept. The records of one entry can come in several polls:
        /// those at the position of the entry given last get that entry again, and the log is read
        /// from there on. With no entry given yet (a new reader, a resume), the log is read from the
        /// end of an earlier entry.
        private void readEntries() {
            ClientBlockReader.Entry again = givenLast;
            int known = 0;
            if (again != null) {
                while (known < places.size() && places.get(known).logPosition() == givenLastPosition) {
                    entries.add(again);
                    known++;
                }
            }
            if (known < places.size()) {
                reader.read(again != null ? givenLastPosition : from, places.subList(known, places.size()), entries);
            }
        }
    }

    private void rethrowStop() {
        RuntimeException stopped = stop;
        if (stopped != null) {
            throw stopped;
        }
    }

    /// The reader's rules and its place. For a reader opened with blocks, the scan's place can be
    /// ahead of what the handler was given, when an entry was refused: use [#lastDelivered].
    ///
    /// @return the scan
    public OutputRecordingScan scan() {
        return scan;
    }

    /// The place to start after next time: the last record that the handler was given, or the place
    /// that the reader was started after if it was given none. For a reader opened with blocks that
    /// is not the scan's place when an entry was refused.
    ///
    /// @return the place, or `null` for a reader started at the front whose handler was given
    ///         nothing
    public OutputRecordingScan.@Nullable Place lastDelivered() {
        Blocks waiting = blocks;
        return waiting == null ? scan.last() : waiting.last;
    }

    /// The first incarnation of the log whose output a member's archive records.
    ///
    /// @param archive a client of the member's archive
    /// @return the incarnation, or 0 if the member has no output recording
    public static long firstIncarnation(final AeronArchive archive) {
        long[] first = new long[1];
        archive.listRecordingsForUri(0L, 1, OutputRecording.ALIAS_PREFIX, OutputRecording.STREAM_ID,
                (controlSessionId, correlationId, id, startTimestamp, stopTimestamp, startPosition, stopPosition,
                        initialTermId, segmentFileLength, termBufferLength, mtuLength, sessionId, streamId,
                        strippedChannel, originalChannel, sourceIdentity) ->
                        first[0] = OutputRecording.firstIncarnation(strippedChannel));
        return first[0];
    }

    /// Stops the replay and closes the reader's subscription.
    @Override
    public void close() {
        try {
            archive.stopReplay(replaySession);
        } catch (final ArchiveException e) {
            // The replay had ended by itself.
            image = null;
        }
        CloseHelper.quietClose(subscription);
        Blocks waiting = blocks;
        if (waiting != null) {
            waiting.reader.close();
        }
    }
}
