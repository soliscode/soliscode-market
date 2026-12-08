/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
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

import com.soliscode.market.api.MatchingEvent;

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
            FaultRun run = new FaultRun(processes);
            int victim = fault == Fault.SLOW_FOLLOWER ? (leader + 1) % 3 : leader;
            run.drive(fault, victim);
            long requests = run.client.requestNumber();
            SpikeCluster.await(() -> run.client.unacknowledged() == 0, TIMEOUT, run.work,
                    "every request acknowledged");
            int newLeader = processes.awaitLeader(TIMEOUT, run.work);
            SpikeCluster.await(() -> run.reader.lastEventNumber() == processes.number(newLeader, "eventNumber"),
                    TIMEOUT, run.work, "every event delivered");
            long commands = processes.number(newLeader, "commandNumber");
            List<Integer> members = processes.running();
            SpikeCluster.await(() -> members.stream().allMatch(i -> processes.number(i, "commandNumber") == commands),
                    TIMEOUT, run.work, "every member caught up");
            assertThat(run.client.requestDigest()).isTrue();
            SpikeCluster.await(() -> members.stream()
                    .allMatch(i -> processes.number(i, "digestCommandNumber") == commands), TIMEOUT, run.work,
                    "digests");
            run.report(fault, leader, newLeader, requests, members);
            run.verify(requests, commands, newLeader, members);
            if (fault == Fault.SLOW_FOLLOWER) {
                assertThat(newLeader).as("the leader keeps its role").isEqualTo(leader);
            } else {
                assertThat(newLeader).as("a new leader").isNotEqualTo(leader);
            }
            run.client.close();
            run.reader.close();
        }
    }

    /// One fault run's client, output reader and measurements.
    private static final class FaultRun {
        private final SpikeProcesses processes;
        private final Long2LongHashMap applied = new Long2LongHashMap(-1L);
        private final long[] sentAt = new long[1 << 16];
        private final long[] ackLatency = new long[1 << 16];
        private final long[] delivered = {0};
        private final ClusterCommandClient client;
        private final OutputStreamReader<MatchingEvent> reader;
        private final Runnable work;
        private long firstAckAfter;
        private long faultAt;

        FaultRun(final SpikeProcesses processesArg) {
            this.processes = processesArg;
            Arrays.fill(ackLatency, -1L);
            this.client = processesArg.client(1, this::onAck);
            this.reader = new OutputStreamReader<>(processesArg.clientAeron(), processesArg.outputChannel(),
                    SpikeCluster.OUTPUT_STREAM_ID, new MatchingEventReader(), (eventNumber, command,
                            event) -> delivered[0]++,
                    client::requestReplay);
            client.onNewLeader(reader::onNewLeader);
            this.work = () -> {
                client.poll();
                reader.poll(256);
            };
        }

        private void onAck(final long request, final int outcome, final long command) {
            if (outcome == ClusterProtocol.APPLIED) {
                assertThat(applied.put(request, command)).as("request %d applied twice", request).isEqualTo(-1L);
                ackLatency[(int) request] = System.nanoTime() - sentAt[(int) request];
            } else if (outcome == ClusterProtocol.DUPLICATE) {
                // Applied by the old leader, whose ack was lost: the resend is refused, not applied again.
                applied.putIfAbsent(request, request);
            }
            if (faultAt != 0 && firstAckAfter == 0 && sentAt[(int) request] > faultAt) {
                firstAckAfter = System.nanoTime();
            }
        }

        /// Sends 200 orders a second for 3 s, makes the fault, heals it, and sends for 5 s more.
        private void drive(final Fault fault, final int victim) {
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(11, 4);
            long next = System.nanoTime();
            long faultTime = next + Duration.ofSeconds(3).toNanos();
            long healTime = faultTime + Duration.ofSeconds(fault == Fault.PARTITIONED_LEADER ? 6 : 5).toNanos();
            long stopTime = healTime + Duration.ofSeconds(5).toNanos();
            boolean healed = fault == Fault.CRASH;
            while (System.nanoTime() < stopTime) {
                long now = System.nanoTime();
                if (faultAt == 0 && now >= faultTime) {
                    inject(fault, victim);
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
        }

        private void inject(final Fault fault, final int victim) {
            if (fault == Fault.CRASH) {
                processes.kill(victim);
            } else {
                processes.signal(victim, true);
            }
            faultAt = System.nanoTime();
            LOG.info("{}: member {} at request {}", fault, victim, client.requestNumber());
        }

        private void report(final Fault fault, final int leader, final int newLeader, final long requests,
                final List<Integer> members) {
            long[] during = latenciesBetween(sentAt, ackLatency, requests, faultAt,
                    faultAt + Duration.ofSeconds(5).toNanos());
            long[] before = latenciesBetween(sentAt, ackLatency, requests, 0, faultAt);
            long recovery = firstAckAfter - faultAt;
            LOG.info("{}: leader {} -> {}; {} requests, {} resent; fault to next ack {} ms (heartbeat timeout {} ms);"
                    + " ack p50/p99 before {} / {} µs, in the 5 s after the fault {} / {} µs; {} events, {} gaps "
                    + "recovered; roles {}", fault, leader, newLeader, requests, client.resends(),
                    recovery / 1_000_000, HEARTBEAT_TIMEOUT_MS, percentile(before, 0.5) / 1_000,
                    percentile(before, 0.99) / 1_000, percentile(during, 0.5) / 1_000,
                    percentile(during, 0.99) / 1_000, delivered[0], reader.gaps(),
                    members.stream().map(processes::role).toList());
        }

        private void verify(final long requests, final long commands, final int newLeader,
                final List<Integer> members) {
            assertThat(applied.size()).as("every request acknowledged, applied or as a duplicate")
                    .isEqualTo((int) requests);
            // T-0511: command 1 is the log's incarnation.
            assertThat(commands).as("one command per request: none applied twice").isEqualTo(requests + 1);
            for (long request = 1; request <= requests; request++) {
                assertThat(applied.get(request)).as("request %d in order", request).isEqualTo(request + 1);
            }
            // T-0511: the log's first record is its incarnation's, which is not an event.
            assertThat(delivered[0]).as("every event delivered once")
                    .isEqualTo(processes.number(newLeader, "eventNumber") - 1);
            assertThat(members.stream().map(i -> processes.number(i, "stateDigest")).distinct())
                    .as("every member agrees").hasSize(1);
            assertThat(members.stream().filter(i -> "LEADER".equals(processes.role(i)))).as("one leader").hasSize(1);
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
