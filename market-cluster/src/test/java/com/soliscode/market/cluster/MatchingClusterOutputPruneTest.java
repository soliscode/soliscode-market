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

/// T-0533 (ADR 041, "What a member keeps") — a member prunes its log only before the newest
/// snapshot taken before its recording's last record, so a gap can always be filled: a snapshot, a
/// lost record, another snapshot and a prune, and the gap is filled from the first snapshot. With
/// no gap, the prune goes up to the newest snapshot that the recording covers, and a member
/// restarted after it starts and records.
@Tag("cluster-spike")
class MatchingClusterOutputPruneTest {

    private static final Duration TIMEOUT = MatchingClusterOutputRecordingTest.TIMEOUT;
    private static final int SEGMENT = 1024 * 1024;

    @Test
    @DisplayName("a snapshot, a lost record, a snapshot and a prune: the gap is still filled")
    void aGapCanAlwaysBeFilled() throws InterruptedException {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-prune"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 8, 64 * 1024, SEGMENT)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            int member = (leader + 1) % 3;
            ClusterCommandClient client = cluster.client(1, 1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(13, 4);
            MatchingClusterOutputRecordingTest.send(client, flow, 12_000, work);
            long first = snapshot(cluster, leader, work);
            MatchingClusterOutputRecordingTest.send(client, flow, 12_000, work);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, cluster.service(leader).eventNumber(),
                    work);
            assertThat(first).as("the first snapshot is past the log's first segments").isGreaterThan(2L * SEGMENT);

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
                MatchingClusterOutputRecordingTest.send(client, flow, 2_000, work);
                SpikeCluster.await(() -> inFill.getCount() == 0, TIMEOUT, work, "the gap");
            }

            // Another snapshot, taken while the gap is open, and a prune.
            long second = snapshot(cluster, leader, work);
            assertThat(second).isGreaterThan(first + 2L * SEGMENT);
            assertThat(logStart(cluster, member)).as("nothing was pruned before").isZero();
            prune.countDown();
            assertThat(pruned.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            long keptFrom = logStart(cluster, member);
            assertThat(keptFrom).as("the log is pruned, and only before the snapshot taken before the gap")
                    .isPositive().isLessThanOrEqualTo(first);

            // The gap is filled, from the first snapshot and the log that was kept.
            long records = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, records, work);
            assertThat(recorder.fills()).isGreaterThan(fillsBefore);
            sameRecordings(cluster, member, leader, records, work);

            // With no gap, a prune goes up to the newest snapshot taken before the recording's last record.
            MatchingClusterOutputRecordingTest.send(client, flow, 500, work);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, cluster.service(leader).eventNumber(),
                    work);
            recorder.pruneNow();
            SpikeCluster.await(() -> logStart(cluster, member) > keptFrom, TIMEOUT, work, "the second prune");
            assertThat(logStart(cluster, member)).isGreaterThan(first).isLessThanOrEqualTo(second);
            assertThat(recorder.prunes()).isEqualTo(2L);

            // The member restarted after the prune starts, catches up and records.
            cluster.stop(member);
            MatchingClusterOutputRecordingTest.send(client, flow, 1_000, work);
            cluster.restart(member);
            long later = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, later, work);
            sameRecordings(cluster, member, leader, later, work);
            client.close();
        }
    }

    private static void sameRecordings(final SpikeCluster cluster, final int member, final int other,
            final long records, final Runnable work) {
        MatchingClusterOutputRecordingTest.awaitRecorded(cluster, other, records, work);
        List<byte[]> one = MatchingClusterOutputRecordingTest.read(cluster, member, null, records, work);
        List<byte[]> two = MatchingClusterOutputRecordingTest.read(cluster, other, null, records, work);
        assertThat(one).as("member %d's recording", member).hasSize((int) records);
        for (int i = 0; i < one.size(); i++) {
            assertThat(one.get(i)).as("record %d of member %d", i + 1, member).isEqualTo(two.get(i));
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
