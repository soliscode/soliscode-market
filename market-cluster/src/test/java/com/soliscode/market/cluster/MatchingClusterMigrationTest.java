/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderContext;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.matching.FillIdAllocator;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// ADR 041 (T-0092) — an instrument moves between two shards, each its own matching cluster, while
/// it trades: bids rest on the source, more arrive while the target catches up, and after the
/// cut-over asks sent to the target fill against every one of them. No order is lost or
/// acknowledged twice, no fill id repeats, the target's fills carry its shard id, and the members of
/// each shard agree on their state.
@Tag("cluster-spike")
class MatchingClusterMigrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int MOVING = 1;
    private static final int STAYING = 2;
    private static final int OTHER = 3;
    private static final int BEFORE = 100;
    private static final int DURING = 100;
    private static final int RESEND_MS = 2_000;
    /// Orders measured for allocation while the instrument is tapped.
    private static final int MEASURED = 100;
    /// Orders that warm the tapped and applied paths first (C2 compiles them, and escape analysis
    /// removes the interpreter's allocations, after a few thousand).
    private static final int WARM_UP = 4_000;
    /// Orders per instrument the venues hold: the warm-up's bids rest.
    private static final int CAPACITY = 1 << 14;

    private final List<MutableMatchingCommand> sent = new ArrayList<>();
    private final Map<Long, Integer> newAcks = new HashMap<>();
    /// Fill events by fill id: both sides of a trade carry its id.
    private final Map<Long, Integer> fills = new HashMap<>();
    private long nextOrderId = 1;
    private final ClientBlock block = new ClientBlock();

    @Test
    @DisplayName("an instrument moves to another shard while it trades")
    void anInstrumentMovesToAnotherShardWhileItTrades() {
        try (SpikeCluster source = new SpikeCluster(SpikeCluster.workDir("migration-source"), 3,
                new SpikeVenue(new int[] {MOVING, STAYING}, CAPACITY, 0), "backoff", 2_000, 1 << 14);
             SpikeCluster target = new SpikeCluster(SpikeCluster.workDir("migration-target"), 3,
                new SpikeVenue(new int[] {OTHER}, CAPACITY, 1), "backoff", 2_000, 1 << 14)) {
            source.awaitLeader(TIMEOUT);
            target.awaitLeader(TIMEOUT);
            try (ShardedClusterTransport venue = new ShardedClusterTransport(
                    new ClusterSessionTransport[] {connect(source), connect(target)}, new int[] {0, 0, 0, 1})) {
                migrate(source, target, venue);
            }
        }
    }

    private void migrate(final SpikeCluster source, final SpikeCluster target, final ShardedClusterTransport venue) {
        ShardMigrationAgent agent = new ShardMigrationAgent(venue);
        Runnable work = () -> drainEvents(venue);

        // Bids rest on the source.
        for (int i = 0; i < BEFORE; i++) {
            send(venue, order(MOVING, 0, 100));
            send(venue, order(STAYING, 0, 100));
        }
        SpikeCluster.await(() -> newAcks.size() == sent.size(), TIMEOUT, work, "the first bids");
        refusedAndCancelledMoves(agent);

        // The move starts; more bids arrive while the target catches up.
        agent.begin(MOVING, 1);
        assertThatThrownBy(() -> agent.begin(MOVING, 1)).as("already moving")
                .isInstanceOf(IllegalStateException.class);
        for (int i = 0; i < DURING; i++) {
            send(venue, order(MOVING, 0, 99));
            work.run();
        }
        SpikeCluster.await(() -> progress(agent).state() == ShardMigrationAgent.State.CATCHING_UP
                && progress(agent).lag() == 0 && progress(agent).applied() >= progress(agent).head(), TIMEOUT,
                work, "the target to catch up");
        assertAllocationFree(source, target, venue, agent, work);

        // The cut-over, with orders sent while it happens.
        agent.cutOver(MOVING);
        assertThat(agent.cancel(MOVING)).as("fenced: too late to cancel").isFalse();
        for (int i = 0; i < 10; i++) {
            send(venue, order(MOVING, 1, 100));
        }
        SpikeCluster.await(() -> progress(agent).state() == ShardMigrationAgent.State.ACTIVE
                && venue.shardOf(MOVING) == 1, TIMEOUT, work, "the target to take the instrument");

        // Asks on the target fill against every bid placed on the source.
        for (int i = 10; i < BEFORE; i++) {
            send(venue, order(MOVING, 1, 100));
        }
        for (int i = 0; i < DURING; i++) {
            send(venue, order(MOVING, 1, 99));
        }
        int trades = BEFORE + DURING; // each bid placed on the source fills against one ask
        // T-0533: both sides of every trade, not only its first event: the last trade's second event
        // can arrive after the first, and the assertions below count both.
        SpikeCluster.await(() -> newAcks.size() == sent.size() && fills.size() >= trades
                && fills.values().stream().allMatch(sides -> sides >= 2), TIMEOUT,
                work, "every order acknowledged and the moved book filled");

        assertThat(newAcks.values()).as("every order acknowledged once").containsOnly(1);
        assertThat(newAcks).hasSameSizeAs(sent);
        assertThat(fills).as("one trade per bid placed on the source").hasSize(trades);
        assertThat(fills.values()).as("a fill id on both sides of its trade, and nowhere else").containsOnly(2);
        assertThat(fills.keySet()).as("the moved book's fills are the target's")
                .allMatch(id -> FillIdAllocator.shardOf(id) == 1);
        agreeOnState(source, work);
        agreeOnState(target, work);
    }

    /// A move to the shard the instrument is on, or to none, is refused; a move abandoned before its
    /// fence is cancelled once, and can start again.
    private static void refusedAndCancelledMoves(final ShardMigrationAgent agent) {
        assertThatThrownBy(() -> agent.begin(MOVING, 0)).as("already on that shard")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> agent.begin(MOVING, 2)).as("no such shard")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> agent.begin(MOVING, -1)).as("no such shard")
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(agent.cancel(MOVING)).as("nothing to cancel").isFalse();
        assertThat(agent.progress(MOVING)).isEmpty();

        assertThat(agent.begin(STAYING, 1).state()).isEqualTo(ShardMigrationAgent.State.COPYING);
        assertThat(agent.cancel(STAYING)).isTrue();
        assertThat(agent.progress(STAYING).orElseThrow().state()).isEqualTo(ShardMigrationAgent.State.CANCELLED);
        assertThat(agent.cancel(STAYING)).as("already cancelled").isFalse();
        assertThat(agent.begin(STAYING, 1).state()).as("a cancelled move starts again")
                .isEqualTo(ShardMigrationAgent.State.COPYING);
        assertThat(agent.cancel(STAYING)).isTrue();
    }

    /// T-0092 criterion 1: the hot path stays allocation-free while an instrument moves. Once warm,
    /// a run of orders for it, tapped on the source and applied on the target, allocates nothing on
    /// either shard leader's service thread.
    private void assertAllocationFree(final SpikeCluster source, final SpikeCluster target,
            final ShardedClusterTransport venue, final ShardMigrationAgent agent, final Runnable work) {
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        for (int i = 0; i < WARM_UP; i++) {
            send(venue, order(MOVING, 0, 50 + i % 40)); // bids below every ask: they rest
            work.run();
        }
        SpikeCluster.await(() -> newAcks.size() == sent.size() && progress(agent).lag() == 0, TIMEOUT, work,
                "the warm-up, tapped and applied");
        long sourceThread = source.service(source.awaitLeader(TIMEOUT)).serviceThreadId();
        long targetThread = target.service(target.awaitLeader(TIMEOUT)).serviceThreadId();
        long sourceBefore = threads.getThreadAllocatedBytes(sourceThread);
        long targetBefore = threads.getThreadAllocatedBytes(targetThread);
        for (int i = 0; i < MEASURED; i++) {
            // At the warmed levels: a new level's queue grows as it fills, which is the book's own
            // allocation, not the move's.
            send(venue, order(MOVING, 0, 50 + i % 40));
            work.run();
        }
        SpikeCluster.await(() -> newAcks.size() == sent.size() && progress(agent).lag() == 0
                && progress(agent).applied() >= progress(agent).head(), TIMEOUT, work,
                "the measured orders, tapped and applied");
        assertThat(threads.getThreadAllocatedBytes(sourceThread) - sourceBefore)
                .as("bytes allocated by the source's service thread while tapping").isZero();
        assertThat(threads.getThreadAllocatedBytes(targetThread) - targetBefore)
                .as("bytes allocated by the target's service thread while applying").isZero();
    }

    private static ClusterSessionTransport connect(final SpikeCluster cluster) {
        return ClusterSessionTransport.connect(cluster.clientAeron(), cluster.clientAeronDirectory(),
                cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0", cluster.outputChannel(),
                ClusterProtocol.OUTPUT_STREAM_ID, 1, 1, Duration.ofMillis(RESEND_MS).toNanos());
    }

    private static ShardMigrationAgent.Progress progress(final ShardMigrationAgent agent) {
        return agent.progress(MOVING).orElseThrow();
    }

    /// T-0520: every order goes with a client block of the longest length. The source's tap and the
    /// target's apply carry the command alone, so the move, its books and its allocation are as
    /// without blocks; a tap that copied the block would not fit its record, and stop the member.
    private void send(final ShardedClusterTransport venue, final MutableMatchingCommand command) {
        sent.add(command);
        OrderContext order = new OrderContext(command.orderId(), "L".repeat(ClientBlock.MAX_LENGTH
                - ClientBlock.MIN_LENGTH), command.instrumentId(), 1, command.side(), command.orderType(), 0,
                command.price(), command.quantity(), 0L, 0L, command.accountId(), command.firmId(), 0L, 0L, null, 0L,
                (byte) 0, 0, 0L, 0);
        assertThat(block.encode(ClientBlock.TYPE_ORDER, order, null, null, null)).isTrue();
        assertThat(block.length()).isEqualTo(ClientBlock.MAX_LENGTH);
        assertThat(venue.send(command, block)).isTrue();
    }

    private void drainEvents(final ShardedClusterTransport venue) {
        MatchingEvent event;
        while ((event = venue.poll()) != null) {
            // T-0323: venue events (best prices, phase changes) carry other data in execType.
            if (!EventType.isExecutionReport(event.eventType())) {
                continue;
            }
            if (event.execType() == ExecType.NEW.wireValue()) {
                newAcks.merge(event.orderId(), 1, Integer::sum);
            }
            if ((event.execType() == ExecType.FILL.wireValue() || event.execType() == ExecType.PARTIAL_FILL.wireValue())
                    && event.fillId() != 0) {
                fills.merge(event.fillId(), 1, Integer::sum);
            }
        }
    }

    private MutableMatchingCommand order(final int instrumentId, final int side, final long price) {
        long orderId = nextOrderId++;
        return new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1)
                .instrumentId(instrumentId).orderId(orderId).side(side).orderType(OrderType.LIMIT.wireValue())
                .price(price).quantity(10).accountId(1 + side).firmId(1).clOrdId("");
    }

    /// Every member of a shard has the same state.
    private static void agreeOnState(final SpikeCluster cluster, final Runnable work) {
        int leader = cluster.awaitLeader(TIMEOUT);
        ClusterCommandClient digests = cluster.client(9, 1, (request, outcome, command) -> { });
        // T-0511: a client asks for nothing before it knows the shard's incarnation.
        SpikeCluster.await(() -> digests.incarnation() != 0L, TIMEOUT, digests::poll, "the shard's incarnation");
        assertThat(digests.requestDigest()).isTrue();
        long commands = cluster.service(leader).commandNumber();
        SpikeCluster.await(() -> cluster.running().stream()
                .allMatch(i -> cluster.service(i).digestCommandNumber() == commands), TIMEOUT,
                () -> {
                    digests.poll();
                    work.run();
                }, "digests");
        assertThat(cluster.running().stream().map(i -> cluster.service(i).stateDigest()).distinct()).hasSize(1);
        digests.close();
    }
}
