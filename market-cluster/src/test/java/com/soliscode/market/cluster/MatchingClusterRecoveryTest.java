/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.SplittableRandom;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.cluster.ClusterControl;
import io.aeron.cluster.ConsensusModule;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 spike — restart and catch-up, with a book of production size (100 000 resting orders on
/// four instruments): a follower restarted with no snapshot replays the whole log; a snapshot is
/// taken (its duration, size and the service's pause measured); a follower restarted after it loads
/// the snapshot and replays only what came after. Bytes of log per command are reported.
@Tag("cluster-spike")
class MatchingClusterRecoveryTest {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusterRecoveryTest.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(180);
    private static final int RESTING = 100_000;
    private static final int AFTER_SNAPSHOT = 20_000;

    @Test
    @DisplayName("a restarted member catches up from the log and from a snapshot")
    void aRestartedMemberCatchesUpFromTheLogAndFromASnapshot() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("recovery"), 3,
                new SpikeVenue(4, 1 << 15), "backoff", 2_000, 1 << 16)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            long[] lastAckNanos = {0};
            long[] maxAckGapNanos = {0};
            ClusterCommandClient client = cluster.client(1, 1, (request, outcome, command) -> {
                long now = System.nanoTime();
                if (lastAckNanos[0] != 0) {
                    maxAckGapNanos[0] = Math.max(maxAckGapNanos[0], now - lastAckNanos[0]);
                }
                lastAckNanos[0] = now;
            });
            Runnable work = client::poll;
            NonCrossingFlow flow = new NonCrossingFlow(3, 4);

            long started = System.nanoTime();
            for (int i = 0; i < RESTING; i++) {
                MutableMatchingCommand command = flow.next();
                SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, work, "outbox room");
                work.run();
            }
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the book built");
            long buildNanos = System.nanoTime() - started;
            long commands = cluster.service(leader).commandNumber();
            long logBytes = cluster.service(leader).logPosition();

            // A follower restarted with no snapshot: it replays the whole log.
            int first = (leader + 1) % 3;
            cluster.stop(first);
            long restart = System.nanoTime();
            cluster.restart(first);
            SpikeCluster.await(() -> cluster.member(first) != null
                    && cluster.service(first).commandNumber() == commands, TIMEOUT, work, "replay from the log");
            long logReplayNanos = System.nanoTime() - restart;

            // A snapshot, while a request is acknowledged every millisecond: the longest wait between two
            // acks is the service's pause.
            ConsensusModule.Context context = cluster.member(leader).consensusModule();
            long snapshotsBefore = context.snapshotCounter().get();
            maxAckGapNanos[0] = 0;
            assertThat(ClusterControl.ToggleState.SNAPSHOT.toggle(context.controlToggleCounter())).isTrue();
            long snapshotStarted = System.nanoTime();
            lastAckNanos[0] = snapshotStarted; // the first ping goes now: its wait counts too
            long nextPing = snapshotStarted;
            while (context.snapshotCounter().get() == snapshotsBefore) {
                if (System.nanoTime() >= nextPing) {
                    client.send(flow.next());
                    nextPing += 1_000_000L;
                }
                work.run();
                if (System.nanoTime() - snapshotStarted > TIMEOUT.toNanos()) {
                    throw new IllegalStateException("no snapshot");
                }
            }
            long snapshotNanos = System.nanoTime() - snapshotStarted;
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the pings");
            long pauseNanos = maxAckGapNanos[0];
            LOG.info("Recovery: {} snapshot(s) recorded by the leader", context.snapshotCounter().get());

            // A follower stopped across more commands, restarted after the snapshot.
            int second = (leader + 2) % 3;
            cluster.stop(second);
            for (int i = 0; i < AFTER_SNAPSHOT; i++) {
                MutableMatchingCommand command = flow.next();
                SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, work, "outbox room");
                work.run();
            }
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the later commands");
            long finalCommands = cluster.service(leader).commandNumber();
            restart = System.nanoTime();
            cluster.restart(second);
            SpikeCluster.await(() -> cluster.member(second) != null
                    && cluster.service(second).commandNumber() == finalCommands, TIMEOUT, work,
                    "catch-up from the snapshot");
            long snapshotReplayNanos = System.nanoTime() - restart;

            assertThat(client.requestDigest()).isTrue();
            SpikeCluster.await(() -> cluster.running().stream()
                    .allMatch(i -> cluster.service(i).digestCommandNumber() == finalCommands), TIMEOUT, work,
                    "digests");
            LOG.info("Recovery: book of {} commands built in {} ms; {} bytes of log ({} per command)", commands,
                    buildNanos / 1_000_000, logBytes, logBytes / commands);
            LOG.info("Recovery: restart replaying {} commands from the log: {} ms (launch included)", commands,
                    logReplayNanos / 1_000_000);
            LOG.info("Recovery: snapshot of the {}-order book: {} ms, longest wait for an ack meanwhile {} ms",
                    RESTING, snapshotNanos / 1_000_000, pauseNanos / 1_000_000);
            LOG.info("Recovery: restart from the snapshot plus {} commands: {} ms (launch included)",
                    finalCommands - commands, snapshotReplayNanos / 1_000_000);
            assertThat(cluster.running().stream().map(i -> cluster.service(i).stateDigest()).distinct())
                    .as("every member agrees after the restarts").hasSize(1);
            client.close();
        }
    }

    /// Resting limit orders that never cross: bids 900..999, asks 1001..1100.
    private static final class NonCrossingFlow {
        private final SplittableRandom random;
        private final int instruments;
        private final MutableMatchingCommand command = new MutableMatchingCommand();
        private long orderId = 1;

        NonCrossingFlow(final long seed, final int instrumentsArg) {
            this.random = new SplittableRandom(seed);
            this.instruments = instrumentsArg;
        }

        MutableMatchingCommand next() {
            long id = orderId++;
            int side = random.nextInt(2);
            command.reset();
            command.commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                    .instrumentId(1 + (int) (id % instruments)).orderId(id).side(side)
                    .orderType(OrderType.LIMIT.wireValue())
                    .price(side == 0 ? 900 + random.nextInt(100) : 1_001 + random.nextInt(100))
                    .quantity(1 + random.nextInt(100)).accountId(1 + random.nextInt(8)).firmId(1).clOrdId("");
            return command;
        }
    }
}
