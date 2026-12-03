/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.agrona.concurrent.UnsafeBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.ExclusivePublication;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;

/// T-0539 (ADR 055, section 11) — names the recording of the shard's log in a member's archive, for
/// a reader on another host. Only the cluster's own files on the member's host say which recording
/// is the log, and an archive has no place for a note, so the name is a recording: a marker on a
/// stream of its own whose channel's alias holds the log recording's id. It holds one message, the
/// id again.
///
/// The member's recorder makes the marker ([#ensure]); a reader finds it ([#find]). Thread safety:
/// static methods; `ensure` runs on the recorder's thread.
public final class LogRecordingMarker {

    /// The stream of the marker recordings.
    public static final int STREAM_ID = 4202;

    /// What a marker's alias starts with; the log recording's id follows, in decimal.
    public static final String ALIAS_PREFIX = "market-log-";

    private static final Logger LOG = LoggerFactory.getLogger(LogRecordingMarker.class);
    private static final long WAIT_NANOS = TimeUnit.SECONDS.toNanos(10);

    private LogRecordingMarker() {
    }

    /// Makes the archive name the log's recording: removes the markers of other recordings (the
    /// member was seeded again), and adds one for this recording if there is none.
    ///
    /// @param aeron the recorder's Aeron client, on the member's media driver
    /// @param archive the member's archive
    /// @param logRecordingId the recording of the cluster's log
    /// @throws IllegalStateException if the archive does not record the marker in time
    static void ensure(final Aeron aeron, final MemberArchive archive, final long logRecordingId) {
        boolean named = false;
        for (final MemberArchive.Recording marker : archive.find(ALIAS_PREFIX, STREAM_ID)) {
            if (named(marker.channel()) == logRecordingId && marker.stopPosition() > marker.startPosition()
                    && !named) {
                named = true;
            } else {
                archive.archive().purgeRecording(marker.recordingId());
                LOG.info("Removed the marker recording {} ({}): the log's recording is {}", marker.recordingId(),
                        marker.channel(), logRecordingId);
            }
        }
        if (!named) {
            write(aeron, archive.archive(), logRecordingId);
        }
    }

    private static void write(final Aeron aeron, final AeronArchive archive, final long logRecordingId) {
        String channel = "aeron:ipc?alias=" + ALIAS_PREFIX + logRecordingId + "|term-length=64k";
        try (ExclusivePublication publication = aeron.addExclusivePublication(channel, STREAM_ID)) {
            String recorded = ChannelUri.addSessionId(channel, publication.sessionId());
            archive.startRecording(recorded, STREAM_ID, SourceLocation.LOCAL, true);
            UnsafeBuffer message = new UnsafeBuffer(new byte[Long.BYTES]);
            message.putLong(0, logRecordingId);
            long deadline = System.nanoTime() + WAIT_NANOS;
            while (publication.offer(message) < 0) {
                if (System.nanoTime() - deadline > 0) {
                    throw new IllegalStateException("the archive did not record the marker of log recording "
                            + logRecordingId);
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            // The recording stops, with its message on disk, when the publication closes (auto-stop).
        }
        LOG.info("Named the log's recording {} in the member's archive", logRecordingId);
    }

    /// The recording of the shard's log that a member's archive names.
    ///
    /// @param archive a client of the member's archive
    /// @return the log's recording id
    /// @throws OutputRecordingException with [OutputRecordingException.Reason#UNAVAILABLE] if the
    ///         archive names no log recording, or more than one, or one that it does not hold
    public static long find(final AeronArchive archive) {
        List<Long> named = new ArrayList<>(1);
        archive.listRecordingsForUri(0L, Integer.MAX_VALUE, ALIAS_PREFIX, STREAM_ID, (controlSessionId,
                correlationId, id, startTimestamp, stopTimestamp, startPosition, stopPosition, initialTermId,
                segmentFileLength, termBufferLength, mtuLength, sessionId, streamId, strippedChannel,
                originalChannel, sourceIdentity) -> {
                    if (stopPosition > startPosition) {
                        named.add(named(strippedChannel));
                    }
                });
        if (named.size() != 1 || named.get(0) < 0L) {
            throw new OutputRecordingException(OutputRecordingException.Reason.UNAVAILABLE, "the member's archive "
                    + "names " + named.size() + " log recordings");
        }
        long logRecordingId = named.get(0);
        int[] found = new int[1];
        archive.listRecording(logRecordingId, (controlSessionId, correlationId, id, startTimestamp, stopTimestamp,
                startPosition, stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength,
                sessionId, streamId, strippedChannel, originalChannel, sourceIdentity) -> found[0]++);
        if (found[0] != 1) {
            throw new OutputRecordingException(OutputRecordingException.Reason.UNAVAILABLE, "the member's archive "
                    + "names log recording " + logRecordingId + " and does not hold it");
        }
        return logRecordingId;
    }

    /// The recording id in a marker's channel, or -1 if the channel is not a marker's.
    static long named(final String channel) {
        String alias = ChannelUri.parse(channel).get("alias");
        if (alias == null || !alias.startsWith(ALIAS_PREFIX)) {
            return -1L;
        }
        try {
            return Long.parseLong(alias.substring(ALIAS_PREFIX.length()));
        } catch (final NumberFormatException e) {
            return -1L;
        }
    }
}
