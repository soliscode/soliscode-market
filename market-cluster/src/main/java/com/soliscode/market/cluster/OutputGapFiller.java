/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.util.List;

import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.cluster.client.AeronCluster;
import io.aeron.cluster.codecs.MessageHeaderDecoder;
import io.aeron.cluster.codecs.SessionMessageHeaderDecoder;
import io.aeron.cluster.codecs.TimerEventDecoder;
import io.aeron.logbuffer.Header;

/// T-0533 (ADR 041, "Filling a gap") — makes again, outside the service, the output records that a
/// member's recording lacks.
///
/// It runs a second service of the shard with a venue of its own and no cluster behind it
/// ([ShardService#detachedCopy]), loads the member's newest snapshot taken before the
/// recording's last record, and applies the member's recorded log from that snapshot's position,
/// with the log's own timestamps and positions. The service's output stream writes the records
/// that the recording lacks to the [OutputStream.FillSink], after it has compared the recording's
/// last record with the one it makes again.
///
/// It applies the log only up to a position that the member's live service has applied, which is
/// committed, a stretch at a time ([#advance]); the replays have a start and a length, so nothing
/// past that position reaches it.
///
/// Thread safety: one thread, the member's recorder.
final class OutputGapFiller {

    private static final Logger LOG = LoggerFactory.getLogger(OutputGapFiller.class);

    private final MemberArchive archive;
    private final ShardService service;
    private final long logRecordingId;
    private final MessageHeaderDecoder messageHeader = new MessageHeaderDecoder();
    private final SessionMessageHeaderDecoder sessionHeader = new SessionMessageHeaderDecoder();
    private final TimerEventDecoder timerEvent = new TimerEventDecoder();
    private long position;

    private OutputGapFiller(final MemberArchive archiveArg, final ShardService serviceArg,
            final long logRecordingIdArg, final long positionArg) {
        this.archive = archiveArg;
        this.service = serviceArg;
        this.logRecordingId = logRecordingIdArg;
        this.position = positionArg;
    }

    /// Where a fill starts from.
    ///
    /// @param snapshot the snapshot to load, or `null` to start from the log's first entry
    /// @param firstRecord the number of the first record that can be made from there
    record Base(MemberArchive.@Nullable Snapshot snapshot, long firstRecord) {
    }

    /// Picks where a fill starts: the newest snapshot whose record number is at most `atMost` and
    /// from whose position the member has the log; with none, the log's first entry, if the member
    /// has the log from its start.
    ///
    /// @param snapshots the member's snapshots, oldest first
    /// @param logStart where the member's log recording starts
    /// @param atMost the highest record number that the snapshot may hold
    /// @return the base, or `null` if nothing that the member keeps reaches back that far
    static @Nullable Base base(final List<MemberArchive.Snapshot> snapshots, final long logStart,
            final long atMost) {
        MemberArchive.Snapshot picked = null;
        for (final MemberArchive.Snapshot snapshot : snapshots) {
            if (snapshot.recordNumber() <= atMost && snapshot.logPosition() >= logStart) {
                picked = snapshot;
            }
        }
        if (picked != null) {
            return new Base(picked, picked.recordNumber() + 1);
        }
        return logStart == 0L ? new Base(null, 1L) : null;
    }

    /// Where a new recording starts on a member that has no recording: the first record that the
    /// member can make. That is record 1 if it has the log from its start, and else the record
    /// after its oldest snapshot from whose position it has the log.
    ///
    /// @param snapshots the member's snapshots, oldest first
    /// @param logStart where the member's log recording starts
    /// @return the base, or `null` if the member has neither
    static @Nullable Base oldest(final List<MemberArchive.Snapshot> snapshots, final long logStart) {
        if (logStart == 0L) {
            return new Base(null, 1L);
        }
        for (final MemberArchive.Snapshot snapshot : snapshots) {
            if (snapshot.logPosition() >= logStart) {
                return new Base(snapshot, snapshot.recordNumber() + 1);
            }
        }
        return null;
    }

    /// Starts a fill.
    ///
    /// @param archive the member's archive
    /// @param live the member's service, which makes the second one
    /// @param base where the fill starts
    /// @param from the number of the first record that the recording lacks
    /// @param lastRecord the recording's last record, compared with the one made again; `null` if
    ///        there is none to compare
    /// @param lastLength its length
    /// @param sink where the records go
    /// @return the filler, at the base's position
    static OutputGapFiller start(final MemberArchive archive, final ShardService live, final Base base,
            final long from,
            final @Nullable DirectBuffer lastRecord, final int lastLength, final OutputStream.FillSink sink) {
        MemberArchive.Recording log = archive.log();
        if (log == null) {
            throw new IllegalStateException("the member has no log recording");
        }
        ShardService detached = live.detachedCopy();
        MemberArchive.Snapshot snapshot = base.snapshot();
        detached.startDetached(snapshot == null ? null : archive.readSnapshot(snapshot.recordingId()));
        detached.output().fill(sink, from, lastRecord, lastLength);
        long start = snapshot == null ? log.startPosition() : snapshot.logPosition();
        LOG.info("Filling the output recording from record {}: a second venue, {} and the log from position {}",
                from, snapshot == null ? "no snapshot" : "the snapshot at record " + snapshot.recordNumber(), start);
        return new OutputGapFiller(archive, detached, log.recordingId(), start);
    }

    /// Applies the log up to a position.
    ///
    /// @param to a log position that the member's service has applied: the end of an entry
    /// @throws RecordingRefusedException if the record made again at the recording's end is not the
    ///         one recorded
    void advance(final long to) {
        if (to > position) {
            position = archive.replay(logRecordingId, position, to, this::onLogMessage);
        }
    }

    private boolean onLogMessage(final DirectBuffer buffer, final int offset, final int length,
            final Header header) {
        messageHeader.wrap(buffer, offset);
        if (messageHeader.schemaId() == MessageHeaderDecoder.SCHEMA_ID
                && messageHeader.templateId() == SessionMessageHeaderDecoder.TEMPLATE_ID) {
            sessionHeader.wrap(buffer, offset + MessageHeaderDecoder.ENCODED_LENGTH, messageHeader.blockLength(),
                    messageHeader.version());
            service.applyLogged(sessionHeader.timestamp(), buffer, offset + AeronCluster.SESSION_HEADER_LENGTH,
                    length - AeronCluster.SESSION_HEADER_LENGTH, header);
        }
        // T-0614 (ADR 066, section 2): a service's timer events are entries that write records too.
        if (messageHeader.schemaId() == MessageHeaderDecoder.SCHEMA_ID
                && messageHeader.templateId() == TimerEventDecoder.TEMPLATE_ID) {
            timerEvent.wrap(buffer, offset + MessageHeaderDecoder.ENCODED_LENGTH, messageHeader.blockLength(),
                    messageHeader.version());
            service.applyLoggedTimer(timerEvent.correlationId(), timerEvent.timestamp(), header.position());
        }
        return true;
    }

    /// The log position that the filler has applied.
    ///
    /// @return the position
    long position() {
        return position;
    }

    /// The number of the last record that the filler has made.
    ///
    /// @return the number
    long recordNumber() {
        return service.output().eventNumber();
    }
}
