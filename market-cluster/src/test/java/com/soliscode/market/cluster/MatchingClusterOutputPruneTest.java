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
import java.util.concurrent.atomic.AtomicBoolean;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.Aeron;
import io.aeron.Subscription;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusterControl;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.RecordingLog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0533 and T-0520 (ADR 041, "What a member keeps") — a member prunes its log only before the
/// newest snapshot taken before its recording's last record, so a gap can always be filled, and
/// never an entry that a record of its recording points into, so a reader of the recording can read
/// every record's client block.
///
/// The member is one whose recording starts after its log's start, as a member seeded from a
/// snapshot has it: on a member whose recording starts with the log, the second rule frees nothing
/// until the output has a retention time (T-0524).
@Tag("cluster-spike")
class MatchingClusterOutputPruneTest {

    private static final Duration TIMEOUT = MatchingClusterOutputRecordingTest.TIMEOUT;
    private static final int SEGMENT = 1024 * 1024;

    @Test
    @DisplayName("a prune stops before the entry of the recording's first record, and a gap is still filled")
    void aPruneKeepsWhatTheRecordingPointsInto() throws InterruptedException {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-prune"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 8, 64 * 1024, SEGMENT)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            int member = (leader + 1) % 3;
            ClusterCommandClient client = cluster.client(1, 1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(13, 4);
            MatchingClusterClientBlockTest.Sent sent = new MatchingClusterClientBlockTest.Sent();
            sent.send(client, flow, 6_000, work);
            long seedSnapshot = snapshot(cluster, leader, work);
            assertThat(seedSnapshot).as("the seed's snapshot is past the log's first segments")
                    .isGreaterThan(3L * SEGMENT);
            sent.send(client, flow, 500, work);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, cluster.service(leader).eventNumber(),
                    work);

            // The member as a seeded one: no output recording, and a log that starts two segments
            // before the snapshot. Its new recording starts with the first record after that snapshot.
            File memberDir = cluster.member(member).spec().baseDir();
            cluster.stop(member);
            long seededStart;
            try (OfflineOutputRecording offline = new OfflineOutputRecording(memberDir)) {
                seededStart = offline.seed(seedSnapshot - 2L * SEGMENT);
            }
            assertThat(seededStart).isPositive().isLessThanOrEqualTo(seedSnapshot - 2L * SEGMENT);
            cluster.restart(member);
            sent.send(client, flow, 6_000, work);
            long first = snapshot(cluster, leader, work);
            sent.send(client, flow, 6_000, work);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, cluster.service(leader).eventNumber(),
                    work);
            assertThat(first).isGreaterThan(seedSnapshot + 2L * SEGMENT);
            assertThat(logStart(cluster, member)).as("nothing was pruned yet").isEqualTo(seededStart);
            List<byte[]> recorded = MatchingClusterOutputRecordingTest.read(cluster, member, null,
                    cluster.service(leader).eventNumber(), work);
            UnsafeBuffer firstBytes = new UnsafeBuffer(recorded.get(0));
            long firstRecord = firstBytes.getLong(ClusterProtocol.OUT_EVENT_OFFSET);
            long firstEntry = firstBytes.getLong(ClusterProtocol.OUT_POSITION_OFFSET);
            assertThat(firstRecord).as("the recording starts after the seed's snapshot").isGreaterThan(1L);
            assertThat(firstEntry).isGreaterThan(seedSnapshot);

            // A record is lost: the member's recorder stalls until the service gives the recording up.
            OutputRecorder recorder = cluster.member(member).recorder();
            long fillsBefore = recorder.fills();
            CountDownLatch inFill = new CountDownLatch(1);
            CountDownLatch prune = new CountDownLatch(1);
            CountDownLatch pruned = new CountDownLatch(1);
            AtomicBoolean once = new AtomicBoolean();
            recorder.hook(point -> {
                if ("fill".equals(point) && once.compareAndSet(false, true)) {
                    inFill.countDown();
                    try {
                        prune.await();
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    recorder.pruneHeld();
                    pruned.countDown();
                }
            });
            try (Aeron local = Aeron.connect(new Aeron.Context()
                    .aeronDirectoryName(cluster.memberAeronDirectory(member)));
                    Subscription stuck = local.addSubscription("aeron:ipc", OutputRecording.STREAM_ID)) {
                SpikeCluster.await(stuck::isConnected, TIMEOUT, work, "the stuck subscriber");
                sent.send(client, flow, 2_000, work);
                SpikeCluster.await(() -> inFill.getCount() == 0, TIMEOUT, work, "the gap");
            }

            // Another snapshot, taken while the gap is open, and a prune.
            long second = snapshot(cluster, leader, work);
            assertThat(second).isGreaterThan(first + 2L * SEGMENT);
            prune.countDown();
            assertThat(pruned.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            long keptFrom = logStart(cluster, member);
            assertThat(keptFrom).as("the log is pruned").isGreaterThan(seededStart);
            assertThat(keptFrom).as("T-0520: and not the entry of the recording's first record")
                    .isLessThan(firstEntry);
            assertThat(keptFrom + SEGMENT).as("which the snapshot before the gap alone would have removed: "
                    + "its segment starts later").isLessThanOrEqualTo(first);
            assertThat(OutputRecorder.keepFrom(first, firstEntry, seededStart)).isEqualTo(firstEntry - 1);
            assertThat(recorder.prunes()).isEqualTo(1L);

            // The gap is filled, from the snapshot before it and the log that was kept.
            long records = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, records, work);
            assertThat(recorder.fills()).isGreaterThan(fillsBefore);
            sameRecordings(cluster, member, leader, records, work);

            // With no gap, a prune by the member's own timer would go up to the newest snapshot under
            // T-0533's rule alone. It frees nothing more: the first record's entry is still pointed at.
            long third = snapshot(cluster, leader, work);
            sent.send(client, flow, 500, work);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, cluster.service(leader).eventNumber(),
                    work);
            recorder.pruneNow();
            SpikeCluster.await(() -> recorder.keptBeforeSnapshotBytes() == third - keptFrom, TIMEOUT, work,
                    "the second prune");
            assertThat(logStart(cluster, member)).as("the log's start has not moved").isEqualTo(keptFrom);
            assertThat(recorder.prunes()).isEqualTo(1L);
            records = cluster.service(leader).eventNumber();

            // A reader reads the block of every record that the member's recording holds, the first
            // included, from the log that the member kept.
            List<MatchingClusterClientBlockTest.Read> reads = MatchingClusterClientBlockTest.read(cluster, member,
                    null, records, work);
            assertThat(reads).hasSize((int) (records - firstRecord + 1));
            assertThat(reads.get(0).place().recordNumber()).isEqualTo(firstRecord);
            assertThat(reads.stream().filter(read -> read.entry().block() != null).count())
                    .as("records of new orders, read with their blocks").isGreaterThan(1_000L);
            MatchingClusterClientBlockTest.assertBlocksKnown(reads, sent);

            // A place before the kept log is refused, and named.
            try (AeronArchive archive = cluster.archive(member)) {
                ClientBlockReader reader = new ClientBlockReader(MemberArchive.ofClient(archive.context().aeron(),
                        archive, cluster.replayChannel(member), 4340), MatchingClusterClientBlockTest.logRecording(
                                cluster, member));
                OutputRecordingScan.Place gone = new OutputRecordingScan.Place(1L, 1L, 0, 5L, 1, 5L, keptFrom);
                assertThatThrownBy(() -> reader.read(0L, List.of(gone),
                        new ArrayList<>()))
                        .isInstanceOfSatisfying(ClientBlockException.class, e -> assertThat(e.reason())
                                .isEqualTo(ClientBlockException.Reason.BEFORE_KEPT_LOG))
                        .hasMessageContaining("log position " + keptFrom).hasMessageContaining("no longer kept");
            }

            // The member restarted after the prune starts, catches up and records.
            cluster.stop(member);
            sent.send(client, flow, 1_000, work);
            cluster.restart(member);
            long later = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, later, work);
            sameRecordings(cluster, member, leader, later, work);
            client.close();
        }
    }

    /// A member's recording holds the same records as another's, from its own first record on.
    private static void sameRecordings(final SpikeCluster cluster, final int member, final int other,
            final long records, final Runnable work) {
        MatchingClusterOutputRecordingTest.awaitRecorded(cluster, other, records, work);
        List<byte[]> one = MatchingClusterOutputRecordingTest.read(cluster, member, null, records, work);
        List<byte[]> two = MatchingClusterOutputRecordingTest.read(cluster, other, null, records, work);
        assertThat(two).hasSize((int) records);
        int skipped = two.size() - one.size();
        assertThat(skipped).as("member %d's recording starts later, or with the log", member).isNotNegative();
        for (int i = 0; i < one.size(); i++) {
            assertThat(one.get(i)).as("record %d of member %d", skipped + i + 1, member)
                    .isEqualTo(two.get(skipped + i));
        }
    }

    /// Takes a snapshot on every member.
    ///
    /// @return the log position of the snapshot
    static long snapshot(final SpikeCluster cluster, final int leader, final Runnable work) {
        List<Long> before = new ArrayList<>();
        for (final int i : cluster.running()) {
            before.add(cluster.member(i).consensusModule().snapshotCounter().get());
        }
        ConsensusModule.Context context = cluster.member(leader).consensusModule();
        assertThat(ClusterControl.ToggleState.SNAPSHOT.toggle(context.controlToggleCounter())).isTrue();
        List<Integer> running = cluster.running();
        SpikeCluster.await(() -> {
            for (int i = 0; i < running.size(); i++) {
                if (cluster.member(running.get(i)).consensusModule().snapshotCounter().get() == before.get(i)) {
                    return false;
                }
            }
            return true;
        }, TIMEOUT, work, "a snapshot on every member");
        long position = 0L;
        try (RecordingLog log = new RecordingLog(clusterDir(cluster, leader), false)) {
            for (final RecordingLog.Entry entry : log.entries()) {
                if (entry.type == RecordingLog.ENTRY_TYPE_SNAPSHOT && entry.serviceId == 0) {
                    position = Math.max(position, entry.logPosition);
                }
            }
        }
        return position;
    }

    /// Where a member's log recording starts.
    static long logStart(final SpikeCluster cluster, final int member) {
        long recordingId;
        try (RecordingLog log = new RecordingLog(clusterDir(cluster, member), false)) {
            recordingId = log.findLastTermRecordingId();
        }
        try (AeronArchive archive = cluster.archive(member)) {
            return archive.getStartPosition(recordingId);
        }
    }

    private static File clusterDir(final SpikeCluster cluster, final int member) {
        return new File(cluster.member(member).spec().baseDir(), "cluster");
    }
}
