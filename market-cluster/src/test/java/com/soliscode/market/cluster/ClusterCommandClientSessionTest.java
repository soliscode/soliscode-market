/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 — a producer that sends nothing for longer than the cluster's session timeout (a cold
/// spare before it is named active, a quiet night) keeps its session: an idle client sends
/// keepalives while it is polled, and one that was not polled, and so lost its session, opens a new
/// one and sends its outbox again. The session timeout is shortened to two seconds here.
@Tag("cluster-spike")
class ClusterCommandClientSessionTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final String SESSION_TIMEOUT = "aeron.cluster.session.timeout";
    private static final long IDLE_MILLIS = 5_000;

    @BeforeAll
    static void shortSessionTimeout() {
        System.setProperty(SESSION_TIMEOUT, "2s");
    }

    @AfterAll
    static void restoreSessionTimeout() {
        System.clearProperty(SESSION_TIMEOUT);
    }

    @Test
    @DisplayName("an idle producer that is polled keeps its session")
    void anIdleProducerThatIsPolledKeepsItsSession() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("session-idle"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", 2_000, 1 << 10)) {
            cluster.awaitLeader(TIMEOUT);
            long[] applied = {0};
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> applied[0]++);
            Runnable work = client::poll;
            long deadline = System.nanoTime() + IDLE_MILLIS * 1_000_000L;
            while (System.nanoTime() < deadline) {
                work.run();
                SpikeCluster.pause(10);
            }

            assertThat(client.send(order(1))).isEqualTo(1L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the order after the idle time");
            assertThat(applied[0]).isEqualTo(1L);
            client.close();
        }
    }

    @Test
    @DisplayName("a producer that lost its session reconnects and sends its outbox again")
    void aProducerThatLostItsSessionReconnectsAndSendsItsOutboxAgain() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("session-lost"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", 2_000, 1 << 10)) {
            cluster.awaitLeader(TIMEOUT);
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) -> { });
            Runnable work = client::poll;
            assertThat(client.send(order(1))).isEqualTo(1L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the first order");

            SpikeCluster.pause(IDLE_MILLIS); // not polled: no keepalive, and the cluster closes the session

            assertThat(client.send(order(2))).isEqualTo(2L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "the order after reconnecting");
            int leader = cluster.awaitLeader(TIMEOUT);
            assertThat(cluster.service(leader).commandNumber())
                    .as("the incarnation, the epoch's grant, then two orders").isEqualTo(4L);
            client.close();
        }
    }

    @Test
    @DisplayName("T-0543: the process that opened its epoch first is refused once another opens one")
    void aProducerOfAnOlderEpochIsRefused() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("session-stale"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", 2_000, 1 << 10)) {
            cluster.awaitLeader(TIMEOUT);
            List<Integer> outcomes = new ArrayList<>();
            ClusterCommandClient older = cluster.client(1, (request, outcome, command) -> outcomes.add(outcome));
            assertThat(older.send(order(1))).isEqualTo(1L);
            SpikeCluster.await(() -> older.unacknowledged() == 0, TIMEOUT, older::poll, "the older process's order");
            assertThat(outcomes).containsExactly(ClusterProtocol.APPLIED);
            outcomes.clear();

            ClusterCommandClient newer = cluster.client(1, (request, outcome, command) -> { });
            assertThat(newer.send(order(2))).isEqualTo(1L);
            SpikeCluster.await(() -> newer.unacknowledged() == 0, TIMEOUT, newer::poll, "the newer process's order");
            assertThat(newer.epoch()).as("the shard gave the later process the higher epoch")
                    .isGreaterThan(older.epoch());

            assertThat(older.send(order(3))).isEqualTo(2L);
            assertThat(older.send(order(4))).isEqualTo(3L);
            SpikeCluster.await(() -> !outcomes.isEmpty(), TIMEOUT, older::poll, "a refusal");

            assertThat(outcomes).containsOnly(ClusterProtocol.STALE_EPOCH);
            assertThat(older.unacknowledged()).as("a refusal acknowledges nothing").isEqualTo(2L);
            assertThat(older.fenced()).isTrue();
            assertThat(cluster.service(cluster.awaitLeader(TIMEOUT)).commandNumber())
                    .as("the incarnation, then each process's grant and its first order").isEqualTo(5L);
            older.close();
            newer.close();
        }
    }

    private static MutableMatchingCommand order(final long orderId) {
        MutableMatchingCommand command = new MutableMatchingCommand();
        command.commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1).instrumentId(1).orderId(orderId)
                .side(0).orderType(OrderType.LIMIT.wireValue()).price(1_000).quantity(10).accountId(1).firmId(1)
                .clOrdId("");
        return command;
    }
}
