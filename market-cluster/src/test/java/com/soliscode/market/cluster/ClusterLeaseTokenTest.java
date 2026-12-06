/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.agrona.BufferUtil;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.BreachAction;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.codec.sbe.SbeCodec;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0588 (ADR 060, section 2) — the deciding replica's fence on a real cluster: the role is one
/// producer (4094) whose opens carry the lease's token. A new holder's open fences the old holder,
/// whose actions are then refused; the old holder's late open, under its lower token, is refused and
/// fences it without a grant; a repeated cancelling state cancels nothing more; and a release is
/// echoed in the output.
@Tag("cluster-spike")
class ClusterLeaseTokenTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final int GATEWAY = 7;
    private static final int DECIDER = 4094;
    private static final int RESEND_MS = 2_000;
    private static final int FIRM = 1;

    @Test
    @DisplayName("only the latest holder acts: the old one is refused, its late open fenced, and a repeat cancels once")
    void onlyTheLatestHolderActs() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("lease-token"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            ClusterCommandClient gateway = cluster.client(GATEWAY, (request, outcome, command) -> { });
            gateway.send(order(1));
            SpikeCluster.await(() -> gateway.unacknowledged() == 0, TIMEOUT, gateway::poll, "the firm's order");

            List<Integer> oldOutcomes = new ArrayList<>();
            List<ClusterCommandClient.Fenced> oldTold = new ArrayList<>();
            ClusterCommandClient old = decider(cluster, 5L, oldOutcomes, oldTold);
            assertThat(old.send(breach(BreachAction.ALERT))).isEqualTo(1L);
            SpikeCluster.await(() -> old.unacknowledged() == 0, TIMEOUT, old::poll, "the old holder's state");
            assertThat(oldOutcomes).containsExactly(ClusterProtocol.APPLIED);

            List<Integer> newOutcomes = new ArrayList<>();
            ClusterCommandClient holder = decider(cluster, 6L, newOutcomes, new ArrayList<>());
            assertThat(holder.epoch()).as("the new holder's epoch").isGreaterThan(old.epoch());
            long commands = service.commandNumber();

            oldOutcomes.clear();
            old.send(breach(BreachAction.REJECT_NEW));
            SpikeCluster.await(old::fenced, TIMEOUT, old::poll, "the old holder to be refused");
            assertThat(oldOutcomes).containsOnly(ClusterProtocol.STALE_EPOCH);
            assertThat(oldTold).containsExactly(ClusterCommandClient.Fenced.NEWER_EPOCH);
            assertThat(service.commandNumber()).as("nothing of the old holder was applied").isEqualTo(commands);

            // The old holder's open, made again under its lower token, lands after the new holder's.
            List<ClusterCommandClient.Fenced> lateTold = new ArrayList<>();
            ClusterCommandClient late = cluster.client(DECIDER, (request, outcome, command) -> { });
            late.leaseToken(5L);
            late.onFenced(lateTold::add);
            late.openEpoch();
            SpikeCluster.await(late::fenced, TIMEOUT, late::poll, "the late open to be refused");
            assertThat(lateTold).containsExactly(ClusterCommandClient.Fenced.SUPERSEDED);
            assertThat(late.epoch()).as("given no epoch").isZero();
            assertThat(service.commandNumber()).as("no grant, no command number").isEqualTo(commands);

            long before = service.eventNumber();
            holder.send(breach(BreachAction.CANCEL_ALL));
            holder.send(breach(BreachAction.CANCEL_ALL));
            SpikeCluster.await(() -> holder.unacknowledged() == 0, TIMEOUT, holder::poll, "the holder's states");
            assertThat(newOutcomes).containsExactly(ClusterProtocol.APPLIED, ClusterProtocol.APPLIED);
            assertThat(holder.fenced()).as("the refused open fenced only its asker").isFalse();
            assertThat(cancels(service, before)).as("the repeated cancelling state cancels nothing more")
                    .isEqualTo(1);

            holder.send(new MutableMatchingCommand().commandType(CommandType.BREACH_RELEASE.wireValue())
                    .instrumentId(-1).firmId(FIRM).side(BreachLimit.FIRM_OPEN_EXPOSURE.wireValue()).clOrdId(""));
            SpikeCluster.await(() -> holder.unacknowledged() == 0, TIMEOUT, holder::poll, "the release");
            MatchingEvent echo = event(service, service.eventNumber());
            assertThat(echo.eventType()).isEqualTo(EventType.BREACH_RELEASE_ACK.wireValue());
            assertThat(echo.orderId()).as("the firm").isEqualTo(FIRM);
            assertThat(echo.execType()).as("the limit").isEqualTo(BreachLimit.FIRM_OPEN_EXPOSURE.wireValue());
            assertThat(echo.sessionId()).as("read by every reader").isZero();

            gateway.close();
            old.close();
            late.close();
            holder.close();
        }
    }

    private static ClusterCommandClient decider(final SpikeCluster cluster, final long token,
            final List<Integer> outcomes, final List<ClusterCommandClient.Fenced> told) {
        ClusterCommandClient client = cluster.client(DECIDER, (request, outcome, command) -> outcomes.add(outcome));
        client.leaseToken(token);
        client.onFenced(told::add);
        client.openEpoch();
        SpikeCluster.await(() -> client.epoch() != 0, TIMEOUT, client::poll, "the decider's epoch");
        return client;
    }

    /// The cancels written after a record.
    private static int cancels(final MatchingClusteredService service, final long after) {
        int cancels = 0;
        for (long number = after + 1; number <= service.eventNumber(); number++) {
            MatchingEvent event = event(service, number);
            if (event != null && event.eventType() == EventType.EXEC_REPORT.wireValue()
                    && event.execType() == ExecType.CANCELLED.wireValue()) {
                cancels++;
            }
        }
        return cancels;
    }

    /// An output record's event, or `null` if it is not an event.
    private static MatchingEvent event(final MatchingClusteredService service, final long number) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int length = service.outputRecord(number, record);
        if (ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)) != ClusterProtocol.OUT_EVENT) {
            return null;
        }
        ByteBuffer body = BufferUtil.allocateDirectAligned(ClusterProtocol.MAX_RECORD_LENGTH, 64);
        new UnsafeBuffer(body).putBytes(0, record, ClusterProtocol.OUT_BODY_OFFSET,
                length - ClusterProtocol.OUT_BODY_OFFSET);
        return new SbeCodec().decode(body, 0);
    }

    private static MutableMatchingCommand breach(final BreachAction action) {
        return new MutableMatchingCommand().commandType(CommandType.BREACH_LEVEL.wireValue()).instrumentId(-1)
                .firmId(FIRM).side(BreachLimit.FIRM_OPEN_EXPOSURE.wireValue()).quantity(0b1L)
                .orderType(action.wireValue()).minQuantity(0xD16E57L).clOrdId("");
    }

    private static MutableMatchingCommand order(final long orderId) {
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(1).orderId(orderId).side(0).orderType(OrderType.LIMIT.wireValue()).price(1_000)
                .quantity(10).accountId(1).firmId(FIRM).clOrdId("");
    }
}
