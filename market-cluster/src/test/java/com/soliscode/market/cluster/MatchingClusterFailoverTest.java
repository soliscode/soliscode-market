/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.List;

import org.agrona.collections.Long2LongHashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 spike — the leader is killed under a steady flow of 200 orders a second. Afterwards:
/// every request was applied exactly once and in order (the survivors' state equals a venue that
/// applied the same commands outside the cluster), the output stream reached its consumer with no
/// gap and no duplicate, and the time from the kill to the next acknowledgement is measured against
/// `performance-targets.md` §4.9 (matching failover < 30 s dev; crash to next order < 60 s dev).
@Tag("cluster-spike")
class MatchingClusterFailoverTest {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusterFailoverTest.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final long INTERVAL_NANOS = Duration.ofMillis(5).toNanos(); // 200 a second
    private static final long SEED = 7;
    private static final long HEARTBEAT_TIMEOUT_MS = 2_000;

    @Test
    @DisplayName("when the leader is killed under load no request is lost or duplicated and service resumes")
    void whenTheLeaderIsKilledUnderLoadNoRequestIsLostOrDuplicatedAndServiceResumes() {
        SpikeVenue venue = new SpikeVenue(4, 1 << 15);
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("failover"), 3, venue, "backoff",
                HEARTBEAT_TIMEOUT_MS, 1 << 16)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            Long2LongHashMap applied = new Long2LongHashMap(-1L);
            long[] lastAckAt = {0};
            long[] duplicates = {0};
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> {
                if (outcome == ClusterProtocol.APPLIED) {
                    assertThat(applied.put(request, command)).as("request %d applied twice", request).isEqualTo(-1L);
                } else if (outcome == ClusterProtocol.DUPLICATE) {
                    // Applied by the old leader, whose ack was lost: the resend is refused, not applied again.
                    duplicates[0]++;
                    applied.putIfAbsent(request, request);
                }
                lastAckAt[0] = System.nanoTime();
            });
            long[] delivered = {0};
            OutputStreamReader<MatchingEvent> reader = new OutputStreamReader<>(cluster.clientAeron(),
                    cluster.outputChannel(),
                    SpikeCluster.OUTPUT_STREAM_ID, new MatchingEventReader(), (eventNumber, command,
                            event) -> delivered[0]++,
                    client::requestReplay);
            client.onNewLeader(reader::onNewLeader);
            Runnable work = () -> {
                client.poll();
                reader.poll(256);
            };
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(SEED, 4);

            long next = System.nanoTime();
            long killAt = next + Duration.ofSeconds(3).toNanos();
            long stopAt = killAt + Duration.ofSeconds(12).toNanos();
            long killedAt = 0;
            long requestsAtKill = 0;
            long firstAckAfterKill = 0;
            while (System.nanoTime() < stopAt) {
                long now = System.nanoTime();
                if (killedAt == 0 && now >= killAt) {
                    requestsAtKill = client.requestNumber();
                    cluster.stop(leader);
                    killedAt = System.nanoTime();
                    LOG.info("Leader {} killed after {} requests", leader, requestsAtKill);
                }
                if (now >= next) {
                    SpikeCluster.await(() -> client.send(flow.next()) > 0, TIMEOUT, work, "outbox room");
                    next += INTERVAL_NANOS;
                }
                work.run();
                if (killedAt != 0 && firstAckAfterKill == 0 && lastAckAt[0] > killedAt) {
                    firstAckAfterKill = lastAckAt[0];
                }
            }
            long requests = client.requestNumber();
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "every request acknowledged");
            int newLeader = cluster.awaitLeader(TIMEOUT);
            long events = cluster.service(newLeader).eventNumber();
            SpikeCluster.await(() -> reader.lastEventNumber() == events, TIMEOUT, work, "every event delivered");
            assertThat(client.requestDigest()).isTrue();
            long commands = cluster.service(newLeader).commandNumber();
            List<Integer> survivors = cluster.running();
            SpikeCluster.await(() -> survivors.stream()
                    .allMatch(i -> cluster.service(i).digestCommandNumber() == commands), TIMEOUT, work,
                    "the survivors' digests");

            ReferenceVenue reference = new ReferenceVenue(venue);
            SpikeWorkload.RandomFlow replay = new SpikeWorkload.RandomFlow(SEED, 4);
            for (long i = 0; i < requests; i++) {
                reference.apply(replay.next());
            }
            Duration rto = Duration.ofNanos(firstAckAfterKill - killedAt);
            LOG.info("Failover: leader {} -> {}; {} requests ({} before the kill), {} resent, {} acked as duplicates; "
                    + "kill to next ack {} (heartbeat timeout {} ms); {} events, {} gaps recovered, {} duplicates "
                    + "dropped", leader, newLeader, requests, requestsAtKill, client.resends(), duplicates[0], rto,
                    HEARTBEAT_TIMEOUT_MS, events, reader.gaps(), reader.duplicates());

            assertThat(applied.size()).as("every request acknowledged, applied or as a duplicate")
                    .isEqualTo((int) requests);
            for (long request = 1; request <= requests; request++) {
                // T-0511: command 1 is the log's incarnation. T-0543: command 2 is the epoch's grant.
                assertThat(applied.get(request)).as("request %d's command number", request).isEqualTo(request + 2);
            }
            assertThat(commands).isEqualTo(requests + 2);
            // T-0511: the log's first record is its incarnation's, which is not an event. T-0543: nor
            // is the second, the producer's fence record.
            assertThat(delivered[0]).as("every event delivered once").isEqualTo(events - 2);
            assertThat(survivors.stream().map(i -> cluster.service(i).stateDigest()).distinct())
                    .as("the survivors agree").hasSize(1);
            assertThat(cluster.service(newLeader).canonicalDigest()).as("the book equals the reference's")
                    .isEqualTo(reference.canonicalDigest());
            assertThat(firstAckAfterKill).as("an ack after the kill").isPositive();
            assertThat(rto).as("matching failover RTO (dev SLO 30 s)").isLessThan(Duration.ofSeconds(30));
            client.close();
            reader.close();
        }
    }
}
