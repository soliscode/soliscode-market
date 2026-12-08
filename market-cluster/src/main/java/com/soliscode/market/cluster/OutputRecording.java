/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;


import io.aeron.ChannelUri;
import io.aeron.CommonContext;

/// T-0533 (ADR 041, "The output on disk") — the recording of a shard's output in a member's
/// archive: its stream, the alias that names its log, and the reading of its last record.
///
/// The recording is one Aeron recording of a local stream. It holds the shard's output records in
/// order, each once, with none missing between two: the bytes that the output stream writes, one
/// record to a frame. Its channel's alias is `market-output-` and the log's first incarnation in
/// 16 hex digits, which a fork never changes.
public final class OutputRecording {

    /// The stream of a member's output recording.
    public static final int STREAM_ID = 4200;
    /// The start of the alias of the recording's channel; the log's first incarnation follows.
    public static final String ALIAS_PREFIX = "market-output-";
    /// The term length of the recording's stream: half of it is what the service can be ahead of
    /// the archive before an offer fails.
    public static final int TERM_LENGTH = 16 * 1024 * 1024;

    /// The MTU of the recording's stream, set in its channel so that the media driver's own setting
    /// does not decide it: the longest record and its frame header fit in one frame, so a record is
    /// never fragmented, in the recording or in a replay of it.
    static final int MTU_LENGTH = 1408;

    private OutputRecording() {
    }

    /// The alias of the output recording of a log.
    ///
    /// @param firstIncarnation the log's first incarnation
    /// @return the alias
    public static String alias(final long firstIncarnation) {
        return ALIAS_PREFIX + String.format("%016x", firstIncarnation);
    }

    /// The channel of a new output recording.
    ///
    /// @param firstIncarnation the log's first incarnation
    /// @param termLength the stream's term length
    /// @return the channel
    static String channel(final long firstIncarnation, final int termLength) {
        return "aeron:ipc?term-length=" + termLength + "|mtu=" + MTU_LENGTH + "|alias=" + alias(firstIncarnation);
    }

    /// The log's first incarnation that a recording's channel names.
    ///
    /// @param channel the recording's channel, as the archive keeps it
    /// @return the incarnation, or 0 if the channel has no such alias
    public static long firstIncarnation(final String channel) {
        String alias = ChannelUri.parse(channel).get(CommonContext.ALIAS_PARAM_NAME);
        if (alias == null || !alias.startsWith(ALIAS_PREFIX)) {
            return 0L;
        }
        try {
            return Long.parseUnsignedLong(alias.substring(ALIAS_PREFIX.length()), 16);
        } catch (final NumberFormatException e) {
            return 0L;
        }
    }

    /// Whether bytes are a whole output record of this release's format.
    ///
    /// @param buffer the bytes
    /// @param offset where they start
    /// @param length their length
    /// @param shape T-0616, T-0614: the service's records' lengths (the shortest event body, the longest record)
    /// @return whether they are a record
    static boolean isRecord(final DirectBuffer buffer, final int offset, final int length, final RecordShape shape) {
        if (length < ClusterProtocol.OUT_BODY_OFFSET || length > shape.longestRecord()) {
            return false;
        }
        int kindField = buffer.getInt(offset + ClusterProtocol.OUT_KIND_OFFSET);
        int body = bodyLength(ClusterProtocol.kindOf(kindField), shape);
        return ClusterProtocol.versionOf(kindField) == ClusterProtocol.FORMAT_VERSION
                && body >= 0 && length >= ClusterProtocol.OUT_BODY_OFFSET + body
                && buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET) > 0L;
    }

    /// The shortest body of a record of a kind: what a reader of that kind reads of it.
    ///
    /// @return the length, or -1 for a kind that this release does not write
    private static int bodyLength(final int kind, final RecordShape shape) {
        return switch (kind) {
            case ClusterProtocol.OUT_EVENT -> shape.shortestBody();
            case ClusterProtocol.OUT_MIGRATION, ClusterProtocol.OUT_REFRESHED -> 8;
            case ClusterProtocol.OUT_MD -> ClusterProtocol.OUT_MD_BODY_OFFSET - ClusterProtocol.OUT_BODY_OFFSET;
            case ClusterProtocol.OUT_INCARNATION -> ClusterProtocol.OUT_INCARNATION_BODY_LENGTH;
            // T-0520, T-0543: the header alone; the entry at the record's position says the rest
            case ClusterProtocol.OUT_SUSPENDED, ClusterProtocol.OUT_SUSPENDED_END, ClusterProtocol.OUT_SESSION,
                    ClusterProtocol.OUT_ALIVE -> 0;
            case ClusterProtocol.OUT_FENCE -> ClusterProtocol.OUT_FENCE_BODY_LENGTH;
            default -> -1;
        };
    }

    /// Reads the end of a recording: its last whole record, and where that record ends. A torn
    /// last frame (the archive does not sync by default, and one can survive a power loss) is not
    /// a record: the end that is returned is before it, and the caller cuts the recording there.
    ///
    /// @param archive the member's archive
    /// @param recording the recording
    /// @param end where the recording stops
    /// @param shape T-0616, T-0614: the service's records' lengths (the shortest event body, the longest record)
    /// @return the end, or `null` if the recording holds no record
    /// @throws RecordingRefusedException if a record that is not whole is followed by another, or
    ///         two records in a row are not numbered in a row
    static @Nullable End readEnd(final MemberArchive archive, final MemberArchive.Recording recording,
            final long end, final RecordShape shape) {
        long from = termStart(recording, end);
        while (true) {
            EndScan scan = new EndScan(recording.recordingId(), from, shape);
            archive.replay(recording.recordingId(), from, end, scan);
            if (scan.number > 0L) {
                return new End(scan.number, scan.record, scan.length, scan.endPosition);
            }
            if (from <= recording.startPosition()) {
                // T-0614 (ADR 066, section 3): bytes with no whole record in them (a torn frame, or only a
                // record's opening fragments) are a broken tail, cut at the recording's start.
                return scan.broken || end > recording.startPosition()
                        ? new End(0L, scan.record, 0, recording.startPosition()) : null;
            }
            from = Math.max(recording.startPosition(), from - recording.termLength());
        }
    }

    /// T-0520: the log position of the entry of a recording's first record, read from disk. A
    /// member keeps its log from that entry on, since a reader of the record reads its client block
    /// there.
    ///
    /// @param archive the member's archive
    /// @param recording the recording
    /// @param end where the recording stops
    /// @param shape T-0616, T-0614: the service's records' lengths (the shortest event body, the longest record)
    /// @return the position at which the first record's entry ends, or -1 if the recording's first
    ///         bytes are not a record (it holds none, or a torn one)
    static long firstEntryPosition(final MemberArchive archive, final MemberArchive.Recording recording,
            final long end, final RecordShape shape) {
        long[] position = {-1L};
        long stop = Math.min(end, recording.startPosition() + recording.termLength());
        archive.replay(recording.recordingId(), recording.startPosition(), stop,
                (buffer, offset, length, header) -> {
                    if (isRecord(buffer, offset, length, shape)) {
                        position[0] = buffer.getLong(offset + ClusterProtocol.OUT_POSITION_OFFSET);
                    }
                    return false; // the first message only
                });
        return position[0];
    }

    /// The start of the term that holds the position before `end`: a place where a frame starts.
    private static long termStart(final MemberArchive.Recording recording, final long end) {
        if (end <= recording.startPosition()) {
            return recording.startPosition();
        }
        long start = (end - 1) & -(long) recording.termLength();
        return Math.max(start, recording.startPosition());
    }

    /// The end of a recording.
    ///
    /// @param number the number of its last whole record, 0 if it has none
    /// @param record that record, from offset 0
    /// @param length the record's length
    /// @param position where that record ends: the recording's end, or before a torn frame
    record End(long number, DirectBuffer record, int length, long position) {
    }

    private static final class EndScan implements MemberArchive.Fragments {
        private final long recordingId;
        private final UnsafeBuffer record;
        private long number;
        private int length;
        private long endPosition;
        private boolean broken;
        private final RecordShape shape;

        EndScan(final long recordingIdArg, final long from, final RecordShape shapeArg) {
            this.recordingId = recordingIdArg;
            this.shape = shapeArg;
            this.record = new UnsafeBuffer(new byte[shapeArg.longestRecord()]);
            this.endPosition = from;
        }

        @Override
        public boolean onMessage(final DirectBuffer buffer, final int offset, final int messageLength,
                final io.aeron.logbuffer.Header header) {
            if (broken) {
                throw new RecordingRefusedException("output recording " + recordingId + " holds bytes that are not "
                        + "a record, before " + header.position() + ", and records after them");
            }
            if (!isRecord(buffer, offset, messageLength, shape)) {
                broken = true;
                return true;
            }
            long next = buffer.getLong(offset + ClusterProtocol.OUT_EVENT_OFFSET);
            if (number > 0L && next != number + 1) {
                throw new RecordingRefusedException("output recording " + recordingId + " holds record " + next
                        + " after record " + number + ", before " + header.position());
            }
            number = next;
            length = messageLength;
            record.putBytes(0, buffer, offset, messageLength);
            endPosition = header.position();
            return true;
        }
    }
}
