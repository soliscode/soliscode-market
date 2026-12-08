/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.aeron.archive.client.AeronArchive;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0524 (ADR 063, section 5) — the output's retention on running members: asked now, or set and due at a
/// member's start, a member removes the whole segment files at the front of its output recording, and its
/// recording then starts at a later record.
@Tag("cluster-spike")
class MatchingClusterOutputRetentionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int TERM = 64 * 1024;

    @Test
    @DisplayName("asked now, or set and due, a member removes the front of its output recording")
    void aMemberRemovesTheFrontOfItsRecording() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("output-retention"), 3,
                new SpikeVenue(4, 1 << 12), "backoff", 2_000, 1 << 12, TERM, TERM);
                ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { })) {
            int leader = cluster.awaitLeader(TIMEOUT);
            Runnable work = client::poll;
            new MatchingClusterClientBlockTest.Sent().send(client, new SpikeWorkload.RandomFlow(7, 4), 1_500, work);
            long records = cluster.service(leader).eventNumber();
            for (int member = 0; member < 3; member++) {
                MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, records, work);
                assertThat(firstRecord(cluster, member)).isEqualTo(1L);
            }
            // The segment files' times are of whole seconds on some file systems.
            java.util.concurrent.locks.LockSupport.parkNanos(1_100_000_000L);

            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(5, 4);
            int[] turns = {0};
            // Asked now, every running member; a member applies it while its service writes the output, which it
            // takes back at its next log entry: entries keep coming.
            SpikeCluster.await(cluster::everyMemberTrimmed, TIMEOUT, () -> {
                client.poll();
                if (turns[0]++ % 2_000 == 0) {
                    MatchingClusterDeterminismTest.send(client, flow.next(), work);
                    cluster.askTrim();
                }
            }, "every member to remove the front of its output recording");
            for (int member = 0; member < 3; member++) {
                int index = member;
                SpikeCluster.await(() -> firstRecord(cluster, index) > 1L, TIMEOUT, work,
                        "member " + member + "'s recording to start after its first record");
            }

            // Set, and due at once when a member starts.
            int follower = leader == 0 ? 1 : 0;
            long before = firstRecord(cluster, follower);
            new MatchingClusterClientBlockTest.Sent().send(client, new SpikeWorkload.RandomFlow(9, 4), 1_500, work);
            long more = cluster.service(cluster.awaitLeader(TIMEOUT)).eventNumber();
            MatchingClusterOutputRecordingTest.awaitRecorded(cluster, follower, more, work);
            java.util.concurrent.locks.LockSupport.parkNanos(1_100_000_000L);
            cluster.outputRetention(1L);
            cluster.stop(follower);
            cluster.restart(follower);
            SpikeCluster.await(() -> firstRecord(cluster, follower) > before, TIMEOUT, work,
                    "the restarted member to apply its retention");
        }
    }

    /// The member's recording's first record; 0 while the member is removing its front (a survey that meets a segment
    /// file being removed is refused by the archive, and a reader then passes the member by and asks again).
    private static long firstRecord(final SpikeCluster cluster, final int member) {
        try (AeronArchive archive = cluster.archive(member)) {
            return MemberRecordings.survey(archive, cluster.replayChannel(member), 4370 + member,
                    MatchingEventReader.SHORTEST_BODY).firstRecordNumber();
        } catch (final io.aeron.exceptions.AeronException e) {
            return 0L;
        }
    }
}
