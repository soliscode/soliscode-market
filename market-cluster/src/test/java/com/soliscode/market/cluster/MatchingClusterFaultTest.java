package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.agrona.collections.Long2LongHashMap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 spike — faults with the members in their own processes, under 200 orders a second:
///
/// - **crash**: the leader is killed outright (`kill -9`), as a lost host would be: the followers
///   only notice when its heartbeats stop;
/// - **slow follower**: a follower is stopped (`SIGSTOP`) for 5 s and continued: the leader keeps
///   its majority and its latency, and the follower catches up;
/// - **partitioned leader**: the leader is stopped for longer than the heartbeat timeout, a new one
///   is elected, then the old one continues: it must follow, not lead, and every member agrees.
///
/// Each run checks that every request was applied once and in order, that the output stream reached
/// its consumer whole, and that the members' state agrees, and reports the time from the fault to
/// the next acknowledgement and the latency of acknowledgements meanwhile.
@Tag("cluster-spike-processes")
class MatchingClusterFaultTest {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusterFaultTest.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(90);
    private static final long HEARTBEAT_TIMEOUT_MS = 2_000;
    private static final long INTERVAL_NANOS = Duration.ofMillis(5).toNanos();

    private enum Fault { CRASH, SLOW_FOLLOWER, PARTITIONED_LEADER }

    @Test
    void theLeaderCrashes() {
        run(Fault.CRASH);
    }

    @Test
    void aFollowerStalls() {
        run(Fault.SLOW_FOLLOWER);
    }

    @Test
    @DisplayName("the leader is cut off and comes back")
    void theLeaderIsCutOffAndComesBack() {
        run(Fault.PARTITIONED_LEADER);
    }

    private void run(final Fault fault) {
        try (SpikeProcesses processes = new SpikeProcesses(SpikeCluster.workDir("fault-" + fault), 3, "backoff",
                HEARTBEAT_TIMEOUT_MS)) {
            processes.startCluster();
            int leader = processes.awaitLeader(TIMEOUT, () -> { });
            Long2LongHashMap applied = new Long2LongHashMap(-1L);
            long[] sentAt = new long[1 << 16];
            long[] ackLatency = new long[1 << 16];
            Arrays.fill(ackLatency, -1L);
            long[] firstAckAfter = {0};
            long[] faultAt = {0};
            ClusterCommandClient client = processes.client(1, 1, (request, outcome, command) -> {
                if (outcome == ClusterProtocol.APPLIED) {
                    assertThat(applied.put(request, command)).as("request %d applied twice", request).isEqualTo(-1L);
                    ackLatency[(int) request] = System.nanoTime() - sentAt[(int) request];
                } else if (outcome == ClusterProtocol.DUPLICATE) {
                    // Applied by the old leader, whose ack was lost: the resend is refused, not applied again.
                    applied.putIfAbsent(request, request);
                }
                if (faultAt[0] != 0 && firstAckAfter[0] == 0 && sentAt[(int) request] > faultAt[0]) {
                    firstAckAfter[0] = System.nanoTime();
                }
            });
            long[] delivered = {0};
            OutputStreamReader reader = new OutputStreamReader(processes.clientAeron(), processes.outputChannel(),
                    SpikeCluster.OUTPUT_STREAM_ID, (eventNumber, command, event) -> delivered[0]++,
                    client::requestReplay);
            client.onNewLeader(reader::onNewLeader);
            Runnable work = () -> {
                client.poll();
                reader.poll(256);
            };
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(11, 4);
            int victim = fault == Fault.SLOW_FOLLOWER ? (leader + 1) % 3 : leader;

            long next = System.nanoTime();
            long faultTime = next + Duration.ofSeconds(3).toNanos();
            long healTime = faultTime + Duration.ofSeconds(fault == Fault.PARTITIONED_LEADER ? 6 : 5).toNanos();
            long stopTime = healTime + Duration.ofSeconds(5).toNanos();
            boolean healed = fault == Fault.CRASH;
            while (System.nanoTime() < stopTime) {
                long now = System.nanoTime();
                if (faultAt[0] == 0 && now >= faultTime) {
                    if (fault == Fault.CRASH) {
                        processes.kill(victim);
                    } else {
                        processes.signal(victim, true);
                    }
                    faultAt[0] = System.nanoTime();
                    LOG.info("{}: member {} at request {}", fault, victim, client.requestNumber());
                }
                if (!healed && now >= healTime) {
                    processes.signal(victim, false);
                    healed = true;
                    LOG.info("{}: member {} continued", fault, victim);
                }
                if (now >= next) {
                    long request = client.requestNumber() + 1;
                    sentAt[(int) request] = System.nanoTime();
                    SpikeCluster.await(() -> client.send(flow.next()) > 0, TIMEOUT, work, "outbox room");
                    next += INTERVAL_NANOS;
                }
                work.run();
            }
            long requests = client.requestNumber();
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "every request acknowledged");
            int newLeader = processes.awaitLeader(TIMEOUT, work);
            SpikeCluster.await(() -> reader.lastEventNumber() == processes.number(newLeader, "eventNumber"), TIMEOUT,
                    work, "every event delivered");
            long commands = processes.number(newLeader, "commandNumber");
            List<Integer> members = processes.running();
            SpikeCluster.await(() -> members.stream().allMatch(i -> processes.number(i, "commandNumber") == commands),
                    TIMEOUT, work, "every member caught up");
            assertThat(client.requestDigest()).isTrue();
            SpikeCluster.await(() -> members.stream()
                    .allMatch(i -> processes.number(i, "digestCommandNumber") == commands), TIMEOUT, work, "digests");

            long[] during = latenciesBetween(sentAt, ackLatency, requests, faultAt[0],
                    faultAt[0] + Duration.ofSeconds(5).toNanos());
            long[] before = latenciesBetween(sentAt, ackLatency, requests, 0, faultAt[0]);
            long recovery = firstAckAfter[0] - faultAt[0];
            LOG.info("{}: leader {} -> {}; {} requests, {} resent; fault to next ack {} ms (heartbeat timeout {} ms);"
                    + " ack p50/p99 before {} / {} µs, in the 5 s after the fault {} / {} µs; {} events, {} gaps "
                    + "recovered; roles {}", fault, leader, newLeader, requests, client.resends(),
                    recovery / 1_000_000, HEARTBEAT_TIMEOUT_MS, percentile(before, 0.5) / 1_000,
                    percentile(before, 0.99) / 1_000, percentile(during, 0.5) / 1_000,
                    percentile(during, 0.99) / 1_000, delivered[0], reader.gaps(),
                    members.stream().map(processes::role).toList());

            assertThat(applied.size()).as("every request acknowledged, applied or as a duplicate")
                    .isEqualTo((int) requests);
            assertThat(commands).as("one command per request: none applied twice").isEqualTo(requests);
            for (long request = 1; request <= requests; request++) {
                assertThat(applied.get(request)).as("request %d in order", request).isEqualTo(request);
            }
            assertThat(delivered[0]).as("every event delivered once")
                    .isEqualTo(processes.number(newLeader, "eventNumber"));
            assertThat(members.stream().map(i -> processes.number(i, "stateDigest")).distinct())
                    .as("every member agrees").hasSize(1);
            assertThat(members.stream().filter(i -> "LEADER".equals(processes.role(i)))).as("one leader").hasSize(1);
            if (fault == Fault.SLOW_FOLLOWER) {
                assertThat(newLeader).as("the leader keeps its role").isEqualTo(leader);
            } else {
                assertThat(newLeader).as("a new leader").isNotEqualTo(leader);
            }
            client.close();
            reader.close();
        }
    }

    private static long[] latenciesBetween(final long[] sentAt, final long[] latency, final long requests,
            final long from, final long to) {
        return java.util.stream.LongStream.rangeClosed(1, requests)
                .filter(r -> sentAt[(int) r] >= from && sentAt[(int) r] < to && latency[(int) r] >= 0)
                .map(r -> latency[(int) r]).sorted().toArray();
    }

    private static long percentile(final long[] sorted, final double p) {
        return sorted.length == 0 ? -1L : sorted[(int) Math.min(sorted.length - 1, sorted.length * p)];
    }
}
