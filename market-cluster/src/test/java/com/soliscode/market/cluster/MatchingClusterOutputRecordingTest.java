/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.Aeron;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0533 (ADR 041, "The output on disk") — three members of a shard, each recording its output in
/// its own archive: every member's recording holds every record, the same bytes on each.
@Tag("cluster-spike")
class MatchingClusterOutputRecordingTest {

    static final Duration TIMEOUT = Duration.ofSeconds(120);

    @Test
    @DisplayName("each member records every output record, the same bytes on each member")
    void eachMemberRecordsEveryRecord() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            send(client, new SpikeWorkload.RandomFlow(7, 4), 3_000, work);
            long records = cluster.service(leader).eventNumber();
            assertThat(records).isGreaterThan(3_000L);

            List<List<byte[]>> recordings = new ArrayList<>();
            for (int member = 0; member < 3; member++) {
                awaitRecorded(cluster, member, records, work);
                recordings.add(read(cluster, member, null, records, work));
            }
            for (int member = 0; member < 3; member++) {
                List<byte[]> recording = recordings.get(member);
                assertThat(recording).as("member %d's recording", member).hasSize((int) records);
                for (int i = 0; i < recording.size(); i++) {
                    assertThat(recording.get(i)).as("record %d of member %d", i + 1, member)
                            .isEqualTo(recordings.get(0).get(i));
                }
                assertThat(cluster.member(member).recorder().state()).isEqualTo(OutputRecorder.WRITING);
                assertThat(cluster.member(member).recorder().checked()).isTrue();
            }
            client.close();
        }
    }

    @Test
    @DisplayName("a stalled recorder does not stop acknowledgements, and the gap is filled from the log")
    void aStalledRecorderDoesNotStopAcknowledgements() throws InterruptedException {
        // A ring of 256 records and a recording stream of 64 KiB: a recorder that stalls is overrun at once.
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-stall"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 8, 64 * 1024)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(11, 4);
            send(client, flow, 300, work);
            awaitRecorded(cluster, leader, cluster.service(leader).eventNumber(), work);
            OutputRecorder recorder = cluster.member(leader).recorder();
            long fillsBefore = recorder.fills(); // the start can need one: the ring holds 256 records

            // The recorder stalls: a subscriber of the leader's local stream that never reads holds the
            // publication back, as an archive that cannot write would.
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            try (Aeron local = Aeron.connect(new Aeron.Context()
                    .aeronDirectoryName(cluster.memberAeronDirectory(leader)));
                    Subscription stuck = local.addSubscription("aeron:ipc", OutputRecording.STREAM_ID)) {
                SpikeCluster.await(stuck::isConnected, TIMEOUT, work, "the stuck subscriber");
                send(client, flow, 2_000, work); // every one of them acknowledged
                SpikeCluster.await(() -> recorder.state() == OutputRecorder.FILLING, TIMEOUT, work,
                        "the service to give the recording up");
                assertThat(recorder.behind()).as("records made and not recorded").isGreaterThan(256L);
                assertThat(cluster.member(leader).recorder().checked()).isTrue();

                // The recorder's own thread held where it hands the publication back: acknowledgements go on.
                recorder.hook(point -> {
                    if (!"offer".equals(point)) {
                        return;
                    }
                    held.countDown();
                    try {
                        release.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                send(client, flow, 1_000, work);
            }
            assertThat(held.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).as("the fill reached the hand back").isTrue();
            send(client, flow, 1_000, work);
            release.countDown();
            recorder.hook(null);

            long records = cluster.service(leader).eventNumber();
            awaitRecorded(cluster, leader, records, work);
            assertThat(recorder.fills()).as("gaps filled").isGreaterThan(fillsBefore);
            assertThat(recorder.unfilledSeconds()).isZero();
            int other = (leader + 1) % 3;
            awaitRecorded(cluster, other, records, work);
            List<byte[]> filled = read(cluster, leader, null, records, work);
            List<byte[]> whole = read(cluster, other, null, records, work);
            assertThat(filled).as("the leader's recording, filled from the log").hasSize((int) records);
            for (int i = 0; i < filled.size(); i++) {
                assertThat(filled.get(i)).as("record %d, made again by the filler", i + 1).isEqualTo(whole.get(i));
            }
            client.close();
        }
    }

    @Test
    @DisplayName("a reader takes the output after an identity, from another member too")
    void aReaderTakesTheOutputAfterAnIdentity() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-reader"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            send(client, new SpikeWorkload.RandomFlow(23, 4), 1_000, work);
            long records = cluster.service(leader).eventNumber();
            for (int member = 0; member < 3; member++) {
                awaitRecorded(cluster, member, records, work);
            }
            List<byte[]> all = read(cluster, 0, null, records, work);
            long firstIncarnation = cluster.service(0).rootIncarnation();
            OutputRecordingScan.Place place = OutputRecordingScan.Place.of(firstIncarnation,
                    new UnsafeBuffer(all.get(499)), 0);
            assertThat(place.recordNumber()).isEqualTo(500L);
            assertThat(place.incarnation()).isEqualTo(cluster.service(0).incarnation());

            for (int member = 0; member < 3; member++) {
                List<byte[]> after = read(cluster, member, place, records, work);
                assertThat(after).as("member %d, after record 500", member).hasSize((int) records - 500);
                for (int i = 0; i < after.size(); i++) {
                    assertThat(after.get(i)).isEqualTo(all.get(500 + i));
                }
            }
            try (AeronArchive archive = cluster.archive(1)) {
                assertThat(OutputRecordingReader.firstIncarnation(archive)).isEqualTo(firstIncarnation);
                // A place of another log is refused at once.
                OutputRecordingScan.Place other = new OutputRecordingScan.Place(firstIncarnation + 1,
                        place.incarnation(), 0, place.commandNumber(), 1, 500L, place.logPosition());
                assertThatThrownBy(() -> OutputRecordingReader.open(archive, cluster.replayChannel(1), 4310, other,
                        (p, buffer, offset, length) -> { }, MatchingEventReader.SHORTEST_BODY))
                        .isInstanceOfSatisfying(OutputRecordingException.class, e -> assertThat(e.reason())
                                .isEqualTo(OutputRecordingException.Reason.NOT_OF_THIS_LOG));
            }
            client.close();
        }
    }

    @Test
    @DisplayName("a leader change during a fill: the recording is whole and equal to the others'")
    void aLeaderChangeDuringAFill() throws InterruptedException {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-election"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 8, 64 * 1024)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            int member = (leader + 1) % 3;
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(29, 4);
            send(client, flow, 300, work);
            awaitRecorded(cluster, member, cluster.service(leader).eventNumber(), work);

            // A gap on a follower, and its recorder held in the fill.
            OutputRecorder recorder = cluster.member(member).recorder();
            long fillsBefore = recorder.fills();
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            recorder.hook(point -> {
                if ("fill".equals(point)) {
                    held.countDown();
                    try {
                        release.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            try (Aeron local = Aeron.connect(new Aeron.Context()
                    .aeronDirectoryName(cluster.memberAeronDirectory(member)));
                    Subscription stuck = local.addSubscription("aeron:ipc", OutputRecording.STREAM_ID)) {
                SpikeCluster.await(stuck::isConnected, TIMEOUT, work, "the stuck subscriber");
                send(client, flow, 2_000, work);
                assertThat(held.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).as("the fill").isTrue();
            }

            // The leader is lost while the fill is held, and the two others go on.
            cluster.stop(leader);
            int next = cluster.awaitLeader(TIMEOUT);
            assertThat(next).isNotEqualTo(leader);
            send(client, flow, 1_000, work);
            release.countDown();
            recorder.hook(null);

            long records = cluster.service(next).eventNumber();
            int other = 3 - leader - member;
            awaitRecorded(cluster, member, records, work);
            awaitRecorded(cluster, other, records, work);
            assertThat(recorder.fills()).isGreaterThan(fillsBefore);
            List<byte[]> filled = read(cluster, member, null, records, work);
            List<byte[]> whole = read(cluster, other, null, records, work);
            assertThat(filled).hasSize((int) records);
            for (int i = 0; i < filled.size(); i++) {
                assertThat(filled.get(i)).as("record %d", i + 1).isEqualTo(whole.get(i));
            }
            client.close();
        }
    }

    @Test
    @DisplayName("a recording that the archive stops under the service is extended, and whole")
    void aRecordingStoppedByTheArchiveIsExtended() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-stopped"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            int member = (leader + 1) % 3;
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(31, 4);
            send(client, flow, 300, work);
            awaitRecorded(cluster, member, cluster.service(leader).eventNumber(), work);

            // The archive stops the recording, as it does on an I/O error.
            try (AeronArchive archive = cluster.archive(member)) {
                long[] recordingId = {-1L};
                archive.listRecordingsForUri(0L, 1, OutputRecording.ALIAS_PREFIX, OutputRecording.STREAM_ID,
                        (controlSessionId, correlationId, id, startTimestamp, stopTimestamp, startPosition,
                                stopPosition, initialTermId, segmentFileLength, termBufferLength, mtuLength,
                                sessionId, streamId, strippedChannel, originalChannel, sourceIdentity) ->
                                recordingId[0] = id);
                assertThat(archive.tryStopRecordingByIdentity(recordingId[0])).isTrue();
            }
            OutputRecorder recorder = cluster.member(member).recorder();
            send(client, flow, 300, work); // acknowledged, whatever the recording does
            SpikeCluster.await(() -> recorder.state() != OutputRecorder.WRITING, TIMEOUT, work,
                    "the recorder to see the stop");

            long records = cluster.service(leader).eventNumber();
            awaitRecorded(cluster, member, records, work);
            awaitRecorded(cluster, leader, records, work);
            List<byte[]> extended = read(cluster, member, null, records, work);
            List<byte[]> whole = read(cluster, leader, null, records, work);
            assertThat(extended).hasSize((int) records);
            for (int i = 0; i < extended.size(); i++) {
                assertThat(extended.get(i)).as("record %d", i + 1).isEqualTo(whole.get(i));
            }
            client.close();
        }
    }

    @Test
    @DisplayName("a member with no second venue goes on matching; its gap is not filled, and it says so")
    void aMemberWithNoSecondVenueDoesNotFill() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-no-venue"), 3,
                new SpikeVenue(4, 1 << 12), "backoff", 2_000, 1 << 8, 64 * 1024,
                MatchingClusterMember.Recording.LOG_TERM_LENGTH, false)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(41, 4);
            OutputRecorder recorder = cluster.member(leader).recorder();
            try (Aeron local = Aeron.connect(new Aeron.Context()
                    .aeronDirectoryName(cluster.memberAeronDirectory(leader)));
                    Subscription stuck = local.addSubscription("aeron:ipc", OutputRecording.STREAM_ID)) {
                send(client, flow, 3_000, work); // more than the ring holds, with the recording held back
                SpikeCluster.await(() -> recorder.state() == OutputRecorder.RETRYING, TIMEOUT, work,
                        "the recorder to report that it cannot fill");
            }
            send(client, flow, 500, work); // every one acknowledged
            assertThat(recorder.state()).isIn(OutputRecorder.RETRYING, OutputRecorder.FILLING);
            assertThat(recorder.fills()).isZero();
            assertThat(recorder.behind()).isPositive();
            assertThat(recorder.refusal()).as("not refused: tried again").isNull();
            client.close();
        }
    }

    @Test
    @DisplayName("a last frame that is not a whole record is cut off, and the recording goes on from before it")
    void aTornLastFrameIsCutOff() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-torn"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            int member = (leader + 1) % 3;
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(37, 4);
            send(client, flow, 300, work);
            long before = cluster.service(leader).eventNumber();
            awaitRecorded(cluster, member, before, work);

            // As a power loss can leave it: bytes at the recording's end that are not a record.
            File memberDir = cluster.member(member).spec().baseDir();
            cluster.stop(member);
            try (OfflineOutputRecording offline = new OfflineOutputRecording(memberDir)) {
                offline.appendNotARecord();
                assertThat(offline.end().number()).as("the last whole record").isEqualTo(before);
                assertThat(offline.end().position()).isLessThan(offline.recording().stopPosition());
            }
            send(client, flow, 300, work);
            cluster.restart(member);

            long records = cluster.service(leader).eventNumber();
            awaitRecorded(cluster, member, records, work);
            awaitRecorded(cluster, leader, records, work);
            List<byte[]> cut = read(cluster, member, null, records, work);
            List<byte[]> whole = read(cluster, leader, null, records, work);
            assertThat(cut).hasSize((int) records);
            for (int i = 0; i < cut.size(); i++) {
                assertThat(cut.get(i)).as("record %d", i + 1).isEqualTo(whole.get(i));
            }
            client.close();
        }
    }

    /// Sends commands of a flow and waits for their acknowledgements.
    static void send(final ClusterCommandClient client, final SpikeWorkload.RandomFlow flow, final int count,
            final Runnable work) {
        for (int i = 0; i < count; i++) {
            MutableMatchingCommand command = flow.next();
            SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, work, "outbox room");
            work.run();
        }
        SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the acknowledgements");
    }

    /// Waits until a member's service has made `records` records and written them all to its recording.
    static void awaitRecorded(final SpikeCluster cluster, final int member, final long records, final Runnable work) {
        SpikeCluster.await(() -> cluster.service(member).eventNumber() >= records
                && cluster.member(member).recorder().state() == OutputRecorder.WRITING
                && cluster.member(member).recorder().behind() == 0L, TIMEOUT, work,
                "member " + member + "'s recording up to record " + records);
    }

    /// Reads a member's recording after a place, up to a record number.
    static List<byte[]> read(final SpikeCluster cluster, final int member, final OutputRecordingScan.Place after,
            final long through, final Runnable work) {
        List<byte[]> records = new ArrayList<>();
        long[] last = {after == null ? 0L : after.recordNumber()};
        try (AeronArchive archive = cluster.archive(member);
                OutputRecordingReader reader = OutputRecordingReader.open(archive,
                        cluster.replayChannel(member), 4300 + member, after, (place, buffer, offset, length) -> {
                            byte[] bytes = new byte[length];
                            buffer.getBytes(offset, bytes);
                            records.add(bytes);
                            last[0] = place.recordNumber();
                        }, MatchingEventReader.SHORTEST_BODY)) {
            SpikeCluster.await(() -> {
                reader.poll();
                return last[0] >= through;
            }, TIMEOUT, work, "member " + member + "'s recording read up to record " + through);
        }
        return records;
    }
}
