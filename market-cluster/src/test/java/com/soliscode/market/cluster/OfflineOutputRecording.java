/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;

import org.agrona.concurrent.UnsafeBuffer;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.ChannelUriStringBuilder;
import io.aeron.ExclusivePublication;
import io.aeron.archive.Archive;
import io.aeron.archive.ArchiveThreadingMode;
import io.aeron.archive.ArchivingMediaDriver;
import io.aeron.archive.client.AeronArchive;
import io.aeron.archive.codecs.SourceLocation;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// T-0533 — a stopped member's output recording, opened by an archive of the test's own: to read
/// where it ends, and to append records to it that the member's log did not make, as a restore
/// that put back the log and not the recording leaves them.
final class OfflineOutputRecording implements AutoCloseable {

    private final ArchivingMediaDriver driver;
    private final Aeron aeron;
    private final AeronArchive archive;
    private final MemberArchive member;

    /// Opens a stopped member's archive.
    ///
    /// @param memberDir the member's base directory
    OfflineOutputRecording(final File memberDir) {
        String aeronDir = new File(memberDir, "offline-driver").getAbsolutePath();
        String control = "aeron:ipc?term-length=64k";
        Archive.Context archiveContext = new Archive.Context()
                .aeronDirectoryName(aeronDir)
                .archiveDir(new File(memberDir, "archive"))
                .controlChannel("aeron:udp?endpoint=localhost:" + freePort())
                .localControlChannel(control)
                .replicationChannel("aeron:udp?endpoint=localhost:0")
                .recordingEventsEnabled(false)
                .threadingMode(ArchiveThreadingMode.SHARED)
                .deleteArchiveOnStart(false);
        this.driver = ArchivingMediaDriver.launch(new MediaDriver.Context().aeronDirectoryName(aeronDir)
                .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true), archiveContext);
        this.aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(aeronDir));
        this.archive = AeronArchive.connect(new AeronArchive.Context().aeron(aeron).ownsAeronClient(false)
                .controlRequestChannel(control).controlRequestStreamId(archiveContext.localControlStreamId())
                .controlResponseChannel(control));
        this.member = new MemberArchive(aeron, archive, new File(memberDir, "cluster"),
                new File(memberDir, "archive"), () -> false);
    }

    /// The member's output recording.
    MemberArchive.Recording recording() {
        List<MemberArchive.Recording> found = member.find(OutputRecording.ALIAS_PREFIX, OutputRecording.STREAM_ID);
        if (found.size() != 1) {
            throw new IllegalStateException(found.size() + " output recordings");
        }
        return found.get(0);
    }

    /// The recording's last record.
    OutputRecording.End end() {
        MemberArchive.Recording recording = recording();
        OutputRecording.End end = OutputRecording.readEnd(member, recording, recording.stopPosition(),
                MatchingEventReader.SHORTEST_BODY);
        if (end == null) {
            throw new IllegalStateException("the recording is empty");
        }
        return end;
    }

    /// Appends records that follow the recording's last in number and incarnation, of entries that
    /// the member's log never had: the end of a lost log.
    ///
    /// @param count how many
    /// @return the number of the last one
    long appendLostEnd(final int count) {
        MemberArchive.Recording recording = recording();
        OutputRecording.End end = end();
        OutputStream lost = new OutputStream(64, new MatchingEventWriter());
        lost.shard(end.record().getInt(ClusterProtocol.OUT_SHARD_OFFSET));
        lost.incarnation(end.record().getLong(ClusterProtocol.OUT_INCARNATION_OFFSET));
        lost.restoreEventNumber(end.number());
        long command = end.record().getLong(ClusterProtocol.OUT_COMMAND_OFFSET);
        long position = end.record().getLong(ClusterProtocol.OUT_POSITION_OFFSET);
        List<byte[]> records = new ArrayList<>();
        UnsafeBuffer copy = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        for (int i = 1; i <= count; i++) {
            lost.beginEntry(command + i, position + 96L * i);
            lost.refreshed(0x105EL + i);
            byte[] record = new byte[lost.read(end.number() + i, copy)];
            copy.getBytes(0, record);
            records.add(record);
        }
        append(recording, records);
        return end.number() + count;
    }

    /// T-0520: leaves the member as one seeded with a copy of another's snapshots and of the end of
    /// its log: no output recording, and a log that starts at the segment that holds a position.
    ///
    /// @param logFrom a log position; the log's whole segment files before it are removed
    /// @return where the member's log starts now
    long seed(final long logFrom) {
        archive.purgeRecording(recording().recordingId());
        MemberArchive.Recording log = member.log();
        if (log == null) {
            throw new IllegalStateException("the member has no log");
        }
        long start = AeronArchive.segmentFileBasePosition(log.startPosition(), logFrom, log.termLength(),
                log.segmentLength());
        archive.purgeSegments(log.recordingId(), start);
        return archive.getStartPosition(log.recordingId());
    }

    /// Appends a frame that is not an output record, as a torn write leaves one.
    void appendNotARecord() {
        append(recording(), List.of(new byte[40]));
    }

    private void append(final MemberArchive.Recording recording, final List<byte[]> records) {
        String channel = new ChannelUriStringBuilder().media("ipc").termLength(recording.termLength())
                .mtu(recording.mtuLength())
                .initialPosition(recording.stopPosition(), recording.initialTermId(), recording.termLength()).build();
        try (ExclusivePublication publication = aeron.addExclusivePublication(channel, OutputRecording.STREAM_ID)) {
            archive.extendRecording(recording.recordingId(), ChannelUri.addSessionId(channel,
                    publication.sessionId()), OutputRecording.STREAM_ID, SourceLocation.LOCAL, true);
            for (final byte[] record : records) {
                while (publication.offer(new UnsafeBuffer(record), 0, record.length) <= 0) {
                    Thread.onSpinWait();
                }
            }
            long written = publication.position();
            while (archive.getRecordingPosition(recording.recordingId()) < written) {
                Thread.onSpinWait();
            }
        }
        while (recording().stopPosition() == AeronArchive.NULL_POSITION) {
            Thread.onSpinWait();
        }
    }

    @Override
    public void close() {
        archive.close();
        aeron.close();
        driver.close();
    }

    private static int freePort() {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        } catch (final SocketException e) {
            throw new IllegalStateException(e);
        }
    }
}
