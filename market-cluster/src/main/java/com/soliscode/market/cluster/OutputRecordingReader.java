/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;

import org.agrona.CloseHelper;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.cluster.OutputRecordingException.Reason;

import io.aeron.ChannelUri;
import io.aeron.Image;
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

    private OutputRecordingReader(final AeronArchive archiveArg, final OutputRecordingScan scanArg,
            final Subscription subscriptionArg, final long replaySessionArg, final long recordingIdArg,
            final long imageTimeoutNanos) {
        this.imageDeadline = System.nanoTime() + imageTimeoutNanos;
        this.archive = archiveArg;
        this.scan = scanArg;
        this.onFragment = (buffer, offset, length, header) -> onRecord(buffer, offset, length);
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
    /// @return the reader
    /// @throws OutputRecordingException if the member has no output recording, or more than one, or
    ///         the place is of another log
    public static OutputRecordingReader open(final AeronArchive archive, final String replayChannel,
            final int replayStreamId, final OutputRecordingScan.@Nullable Place after,
            final OutputRecordingScan.Handler handler) {
        return open(archive, replayChannel, replayStreamId, after, handler, IMAGE_TIMEOUT_NANOS);
    }

    /// Opens a reader that waits a given time for the replay to arrive (a test makes it short).
    static OutputRecordingReader open(final AeronArchive archive, final String replayChannel,
            final int replayStreamId, final OutputRecordingScan.@Nullable Place after,
            final OutputRecordingScan.Handler handler, final long imageTimeoutNanos) {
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
        OutputRecordingScan scan = new OutputRecordingScan(firstIncarnation, after, handler);
        long id = found.get(0)[0];
        long session = archive.startReplay(id, found.get(0)[1], AeronArchive.NULL_LENGTH, replayChannel,
                replayStreamId);
        Subscription subscription = archive.context().aeron().addSubscription(
                ChannelUri.addSessionId(replayChannel, (int) session), replayStreamId);
        return new OutputRecordingReader(archive, scan, subscription, session, id, imageTimeoutNanos);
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
        rethrowStop();
        if (fragments == 0 && (replay.isClosed() || replay.isEndOfStream())) {
            throw new OutputRecordingException(Reason.UNAVAILABLE, "the member's archive ended the replay of "
                    + "output recording " + recordingId);
        }
        return fragments;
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

    private void rethrowStop() {
        RuntimeException stopped = stop;
        if (stopped != null) {
            throw stopped;
        }
    }

    /// The reader's rules and its place.
    ///
    /// @return the scan
    public OutputRecordingScan scan() {
        return scan;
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
    }
}
