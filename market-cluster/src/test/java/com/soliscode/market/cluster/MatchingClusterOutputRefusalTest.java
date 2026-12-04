/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0533 (ADR 041, "Old data") — a recording that holds what the member's log did not make is
/// refused: nothing is appended to it and that member stops, when the log makes the record with
/// the recording's last number, and already at a fork when one is applied. The other members go on.
@Tag("cluster-spike")
class MatchingClusterOutputRefusalTest {

    private static final Duration TIMEOUT = MatchingClusterOutputRecordingTest.TIMEOUT;

    @Test
    @DisplayName("a recording whose last record the log does not make: the member stops, nothing is appended")
    void aRecordingWithARecordTheLogDidNotMakeIsRefused() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-refused"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            int member = (leader + 1) % 3;
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(17, 4);
            MatchingClusterOutputRecordingTest.send(client, flow, 300, work);
            long records = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, records, work);

            // The member's recording gets three records that its log never made.
            File memberDir = cluster.member(member).spec().baseDir();
            cluster.stop(member);
            long lostEnd;
            try (OfflineOutputRecording offline = new OfflineOutputRecording(memberDir)) {
                lostEnd = offline.appendLostEnd(3);
            }
            assertThat(lostEnd).isEqualTo(records + 3);

            // The log goes on and makes other records with those numbers.
            MatchingClusterOutputRecordingTest.send(client, flow, 300, work);
            cluster.restart(member);
            MatchingClusterMember restarted = cluster.member(member);
            SpikeCluster.await(() -> restarted.recorder().state() == OutputRecorder.REFUSED, TIMEOUT, work,
                    "the refusal");
            assertThat(restarted.recorder().refusal()).contains("number " + lostEnd)
                    .contains("not the one that this log makes");
            assertThat(restarted.recorder().checked()).isFalse();
            SpikeCluster.await(() -> restarted.stoppedBecause() != null, TIMEOUT, work, "the member to stop itself");
            cluster.stop(member); // returns when the member is closed
            SpikeCluster.await(() -> role(memberDir).equals(MatchingClusterMember.STOPPED_ROLE), TIMEOUT, work,
                    "the stopped member's role file to say so");

            // Nothing was appended, and the other members go on.
            try (OfflineOutputRecording offline = new OfflineOutputRecording(memberDir)) {
                assertThat(offline.end().number()).as("the refused recording is as it was").isEqualTo(lostEnd);
            }
            MatchingClusterOutputRecordingTest.send(client, flow, 200, work);
            long later = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, leader, later, work);
            assertThat(cluster.member(leader).recorder().state()).isEqualTo(OutputRecorder.WRITING);
            client.close();
        }
    }

    private static String role(final File memberDir) {
        try {
            return Files.readString(MatchingClusteredService.roleFile(new File(memberDir, "cluster"))).trim();
        } catch (final IOException e) {
            return "";
        }
    }

    @Test
    @DisplayName("a recording that holds the end of a lost log is refused at the fork, before the log reaches it")
    void theEndOfALostLogIsRefusedAtTheFork() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-recording-fork"), 3,
                new SpikeVenue(4, 1 << 12).withMarketData(), "backoff", 2_000, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            int member = (leader + 1) % 3;
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            MatchingClusterOutputRecordingTest.send(client, new SpikeWorkload.RandomFlow(19, 4), 300, work);
            long records = cluster.service(leader).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, records, work);

            // As after a restore that put back the log and left a longer recording: the member's
            // recording ends 50 records past its log.
            File memberDir = cluster.member(member).spec().baseDir();
            cluster.stop(member);
            long lostEnd;
            try (OfflineOutputRecording offline = new OfflineOutputRecording(memberDir)) {
                lostEnd = offline.appendLostEnd(50);
            }
            cluster.restart(member);
            MatchingClusterMember restarted = cluster.member(member);
            SpikeCluster.await(() -> restarted.service().eventNumber() == records && restarted.isJoined(), TIMEOUT,
                    work, "the member to catch up");
            assertThat(restarted.recorder().state()).as("the log has not made record %d: the offer stands", lostEnd)
                    .isEqualTo(OutputRecorder.FILLING);
            assertThat(restarted.recorder().checked()).as("not reported as checked").isFalse();

            // The operator's fork: its record is numbered below the recording's last.
            // T-0543: a fork is not kept in the outbox: it is offered until the cluster takes it.
            long boundary = client.restoreBoundary();
            SpikeCluster.await(() -> client.sendFork(0x5EED_0000_0000_0533L, boundary) == 0L, TIMEOUT, work,
                    "the fork sent");
            SpikeCluster.await(() -> cluster.service(leader).incarnation() == 0x5EED_0000_0000_0533L, TIMEOUT, work,
                    "the fork");
            SpikeCluster.await(() -> restarted.recorder().state() == OutputRecorder.REFUSED, TIMEOUT, work,
                    "the refusal at the fork");
            assertThat(restarted.recorder().refusal()).contains("record " + lostEnd)
                    .contains("forked from that incarnation at record " + (records + 1))
                    .contains("the end of a log that was lost");
            SpikeCluster.await(() -> restarted.stoppedBecause() != null, TIMEOUT, work, "the member to stop itself");
            cluster.stop(member);

            // The members whose recordings hold only what the log made record the fork, checked.
            long forked = cluster.service(leader).eventNumber();
            assertThat(forked).isEqualTo(records + 1);
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, leader, forked, work);
            assertThat(cluster.member(leader).recorder().checked()).isTrue();
            assertThat(cluster.service(leader).incarnation()).isEqualTo(0x5EED_0000_0000_0533L);
            client.close();
        }
    }
}
