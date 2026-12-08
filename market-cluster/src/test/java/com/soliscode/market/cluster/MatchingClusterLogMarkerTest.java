/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.cluster.OutputRecordingScan.Place;

import io.aeron.archive.client.AeronArchive;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055, sections 2, 3 and 11) — three members of a shard: each member's archive names
/// the recording of its log, a survey of a member answers whether it holds a place without reading
/// its recording through, and a reader that follows the recording reads its entries in few replays.
@Tag("cluster-spike")
class MatchingClusterLogMarkerTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);

    @Test
    @DisplayName("each member names its log's recording, a survey knows where it starts, and a following reader "
            + "gets every record with its block")
    void theLogIsNamedAndFollowed() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("log-marker"), 3,
                new SpikeVenue(4, 1 << 12), "backoff", 2_000, 1 << 12, 64 * 1024);
                ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { })) {
            int leader = cluster.awaitLeader(TIMEOUT);
            Runnable work = client::poll;
            MatchingClusterClientBlockTest.Sent sent = new MatchingClusterClientBlockTest.Sent();
            sent.send(client, new SpikeWorkload.RandomFlow(41, 4), 400, work);
            long records = cluster.service(leader).eventNumber();

            for (int member = 0; member < 3; member++) {
                MatchingClusterOutputRecordingTest.awaitRecorded(cluster, member, records, work);
                int index = member;
                try (AeronArchive archive = cluster.archive(member)) {
                    SpikeCluster.await(() -> named(archive), TIMEOUT, work, "member " + member + " to name its log");
                    assertThat(LogRecordingMarker.find(archive)).as("member %d", member)
                            .isEqualTo(MatchingClusterClientBlockTest.logRecording(cluster, member));

                    MemberRecordings.Survey survey = MemberRecordings.survey(archive, cluster.replayChannel(member),
                            4340 + member, MatchingEventReader.SHORTEST_BODY);
                    assertThat(survey.firstRecordNumber()).isEqualTo(1L);
                    assertThat(survey.firstIncarnation()).isEqualTo(cluster.service(leader).rootIncarnation());
                    assertThat(survey.holds(null)).isEqualTo(MemberRecordings.Holds.YES);

                    List<Place> places = new ArrayList<>();
                    int[] blocks = new int[1];
                    try (OutputRecordingReader reader = OutputRecordingReader.openFollowing(archive,
                            cluster.replayChannel(member), 4350 + member, 4360 + member, null,
                            (place, buffer, offset, length, entry) -> {
                                places.add(place);
                                blocks[0] += entry.block() == null ? 0 : 1;
                            }, Duration.ofMillis(20).toNanos(), 4096, MatchingEventReader.SHORTEST_BODY)) {
                        SpikeCluster.await(() -> {
                            reader.poll();
                            return places.size() >= records;
                        }, TIMEOUT, work, "member " + index + "'s records");
                    }
                    assertThat(places).hasSize((int) records);
                    assertThat(blocks[0]).as("records of entries with a block").isPositive();
                    Place last = places.get(places.size() - 1);
                    assertThat(survey.holds(last)).isEqualTo(MemberRecordings.Holds.YES);
                    assertThat(survey.reached(last)).as("the log is recorded past the last record's entry").isTrue();
                    assertThat(survey.holds(new Place(last.firstIncarnation() + 1, last.incarnation(), 0, 1, 1, 5,
                            64))).isEqualTo(MemberRecordings.Holds.OTHER_LOG);
                }
            }
        }
    }

    private static boolean named(final AeronArchive archive) {
        try {
            LogRecordingMarker.find(archive);
            return true;
        } catch (final OutputRecordingException e) {
            return false;
        }
    }
}
