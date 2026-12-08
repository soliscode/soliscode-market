/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.ArrayList;
import java.util.List;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.archive.client.AeronArchive;

/// T-0539 (ADR 055, section 2) — what a member's archive holds for a reader, found without reading
/// the recording through: the first record of its output recording, the log's recording that it
/// names, and how far its log is recorded. A reader finds its place by reading the recording from
/// its start, so a process that only has to choose a member asks this instead.
///
/// Thread safety: static methods over the caller's archive client.
public final class MemberRecordings {

    private MemberRecordings() {
    }

    /// Whether a member's recording can serve a reader's place.
    public enum Holds {
        /// The recording starts at or before the place, or with the record right after it.
        YES,
        /// The recording starts later (R8 for this member).
        BEHIND,
        /// The recording is of a log with another first incarnation.
        OTHER_LOG
    }

    /// A member's recordings.
    ///
    /// @param firstIncarnation the first incarnation of the log whose output is recorded
    /// @param firstRecordNumber the number of the recording's first record, 0 if it holds none
    /// @param outputEnd how far the output is recorded: a position of the output recording
    /// @param logRecordingId the log's recording that the archive names
    /// @param logPosition how far the log is recorded
    public record Survey(long firstIncarnation, long firstRecordNumber, long outputEnd, long logRecordingId,
            long logPosition) {

        /// Whether the recording can serve a reader that starts after a place: the reader's own
        /// rule for where a recording starts ([OutputRecordingScan#startsBehind]).
        ///
        /// @param after the place, or `null` for a reader that starts at the recording's first record
        /// @return the answer
        public Holds holds(final @Nullable Place after) {
            if (after == null) {
                return Holds.YES;
            }
            if (after.firstIncarnation() != firstIncarnation) {
                return Holds.OTHER_LOG;
            }
            return firstRecordNumber != 0L && OutputRecordingScan.startsBehind(after, firstRecordNumber)
                    ? Holds.BEHIND : Holds.YES;
        }

        /// Whether the member's log is recorded as far as a place's entry: its output for that entry
        /// is then there, or about to be.
        ///
        /// @param after the place, or `null`
        /// @return whether the member has caught up with the place
        public boolean reached(final @Nullable Place after) {
            return after == null || logPosition >= after.logPosition();
        }
    }

    /// Surveys a member's archive.
    ///
    /// @param archive a client of the member's archive
    /// @param replayChannel the channel on which the archive replays to the caller
    /// @param replayStreamId its stream
    /// @param eventBody T-0616: the shortest body of the service's [ClusterProtocol#OUT_EVENT] record
    ///        (a matching shard's is [MatchingEventReader#SHORTEST_BODY])
    /// @return what the archive holds
    /// @throws OutputRecordingException with [OutputRecordingException.Reason#UNAVAILABLE] if the
    ///         member has no output recording, or several, or names no log recording, or several
    public static Survey survey(final AeronArchive archive, final String replayChannel, final int replayStreamId,
            final int eventBody) {
        MemberArchive reader = MemberArchive.ofClient(archive.context().aeron(), archive, replayChannel,
                replayStreamId);
        try {
            return survey(archive, reader, eventBody);
        } finally {
            reader.close();
        }
    }

    private static Survey survey(final AeronArchive archive, final MemberArchive reader, final int eventBody) {
        List<MemberArchive.Recording> output = new ArrayList<>(reader.find(OutputRecording.ALIAS_PREFIX,
                OutputRecording.STREAM_ID));
        if (output.size() != 1) {
            throw new OutputRecordingException(OutputRecordingException.Reason.UNAVAILABLE, "the member's archive "
                    + "holds " + output.size() + " output recordings");
        }
        MemberArchive.Recording recording = output.get(0);
        long logRecordingId = LogRecordingMarker.find(archive);
        long end = end(archive, recording);
        long[] first = new long[1];
        if (end > recording.startPosition()) {
            reader.replay(recording.recordingId(), recording.startPosition(),
                    Math.min(end, recording.startPosition() + recording.termLength()),
                    (buffer, offset, length, header) -> {
                        if (OutputRecording.isRecord(buffer, offset, length, eventBody)) {
                            first[0] = buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET);
                        }
                        return false; // the first message only
                    });
        }
        return new Survey(OutputRecording.firstIncarnation(recording.channel()), first[0], end, logRecordingId,
                end(archive, reader.describe(logRecordingId)));
    }

    /// The number of the last record that a member's output recording holds: read from the
    /// recording's last term, which costs a replay of up to one term. It is asked only before a
    /// reader that is open is moved to this member, since a member's log can be recorded past an
    /// entry whose output it has not recorded yet.
    ///
    /// @param archive a client of the member's archive
    /// @param replayChannel the channel on which the archive replays to the caller
    /// @param replayStreamId its stream
    /// @param eventBody T-0616: the shortest body of the service's [ClusterProtocol#OUT_EVENT] record
    ///        (a matching shard's is [MatchingEventReader#SHORTEST_BODY])
    /// @return the last record's number, 0 if the recording holds none
    /// @throws OutputRecordingException with [OutputRecordingException.Reason#UNAVAILABLE] if the
    ///         member has no output recording, or several
    public static long lastRecordNumber(final AeronArchive archive, final String replayChannel,
            final int replayStreamId, final int eventBody) {
        MemberArchive reader = MemberArchive.ofClient(archive.context().aeron(), archive, replayChannel,
                replayStreamId);
        try {
            List<MemberArchive.Recording> output = reader.find(OutputRecording.ALIAS_PREFIX,
                    OutputRecording.STREAM_ID);
            if (output.size() != 1) {
                throw new OutputRecordingException(OutputRecordingException.Reason.UNAVAILABLE, "the member's "
                        + "archive holds " + output.size() + " output recordings");
            }
            OutputRecording.End last = OutputRecording.readEnd(reader, output.get(0), end(archive, output.get(0)),
                    eventBody);
            return last == null ? 0L : last.number();
        } catch (final RecordingRefusedException e) {
            throw new OutputRecordingException(OutputRecordingException.Reason.UNAVAILABLE, "the end of the "
                    + "member's output recording cannot be read: " + e.getMessage());
        } finally {
            reader.close();
        }
    }

    /// Where a recording ends: its live position while it is being recorded.
    private static long end(final AeronArchive archive, final MemberArchive.Recording recording) {
        long live = archive.getRecordingPosition(recording.recordingId());
        return live != AeronArchive.NULL_POSITION ? live : recording.stopPosition();
    }
}
