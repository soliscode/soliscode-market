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

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.DayClose;
import com.soliscode.market.api.EventType;
import com.soliscode.market.api.ExecType;
import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.api.TimeInForce;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.api.VenueCommandIds;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0523 (ADR 061, sections 1, 2 and 5): venue commands on two real shards, each a three-member cluster in
/// this process. A `CLOSE_DAY` sent twice, or again by the sender's next instance, cancels each shard's
/// Day orders once; a close that reached one shard only before its sender was lost reaches the other when
/// the next instance takes it up, with its id, and the shard that had it passes it over; a kill switch and
/// a venue-wide state change sent again with their id change nothing.
@Tag("cluster-spike")
class VenueCommandClusterTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final int A = 1;
    private static final int B = 2;
    private static final int PRODUCER = 1;
    private static final long MON = 20260105L;
    private static final long TUE = 20260106L;

    private final List<MatchingEvent> events = new ArrayList<>();
    /// Each record once, by its shard's log incarnation and its number: a new instance reads the output again.
    private final java.util.Set<String> seen = new java.util.HashSet<>();
    private long nextOrderId = 1;

    @Test
    @DisplayName("a close sent twice and again by the next instance cancels each shard's day orders once")
    void aCloseSentTwiceAndAgainByTheNextInstanceCancelsOnce() {
        try (SpikeCluster one = shard("venue-commands-a", A, 0); SpikeCluster two = shard("venue-commands-b", B, 1)) {
            ShardedClusterTransport first = venue(one, two);
            long monA = rest(first, A, TimeInForce.DAY);
            long monB = rest(first, B, TimeInForce.DAY);
            long gtc = rest(first, A, TimeInForce.GTC);
            long id = VenueCommandIds.of(PRODUCER, 1);
            sendToEvery(first, closeDay(MON, id));
            sendToEvery(first, closeDay(MON, id)); // a resend: passed over by the venue marks
            sendToEvery(first, closeDay(MON, VenueCommandIds.of(PRODUCER, 2))); // a new id: already
            awaitDayClosed(first, 4);
            first.close();

            // The sender's next instance: the same producer, a new epoch, the count above the last.
            ShardedClusterTransport next = venue(one, two);
            sendToEvery(next, closeDay(MON, VenueCommandIds.of(PRODUCER, 3)));
            long tueA = rest(next, A, TimeInForce.DAY);
            sendToEvery(next, closeDay(TUE, VenueCommandIds.of(PRODUCER, 4)));
            awaitCancelled(next, tueA);
            SpikeCluster.await(() -> dayClosed(DayClose.CLOSED) >= 4, TIMEOUT, () -> drain(next),
                    "both shards' closes of Tuesday");
            next.close();

            assertThat(cancels(monA)).as("each Day order cancelled once").isEqualTo(1);
            assertThat(cancels(monB)).isEqualTo(1);
            assertThat(cancels(gtc)).as("a GTC order stays").isZero();
            assertThat(dayClosed(DayClose.CLOSED)).as("one close of Monday and one of Tuesday in each shard")
                    .isEqualTo(4);
        }
    }

    @Test
    @DisplayName("a close that reached one shard before its sender was lost reaches the other at the take-up")
    void aCloseThatReachedOneShardReachesTheOtherAtTheTakeUp() {
        try (SpikeCluster one = shard("venue-takeup-a", A, 0); SpikeCluster two = shard("venue-takeup-b", B, 1)) {
            ShardedClusterTransport lost = venue(one, two);
            long onA = rest(lost, A, TimeInForce.DAY);
            long onB = rest(lost, B, TimeInForce.DAY);
            long id = VenueCommandIds.of(PRODUCER, 1);
            offer(lost, 0, closeDay(MON, id)); // the sender is lost after shard 0
            awaitCancelled(lost, onA);
            lost.close();

            // The next instance takes it up from the read-back: shard 1 lacks it; it is sent to both here,
            // and shard 0, which has it, passes it over.
            ShardedClusterTransport next = venue(one, two);
            sendToEvery(next, closeDay(MON, id));
            awaitCancelled(next, onB);
            next.close();

            assertThat(cancels(onA)).isEqualTo(1);
            assertThat(cancels(onB)).isEqualTo(1);
            assertThat(dayClosed(DayClose.CLOSED)).as("one close in each shard, no second in shard 0").isEqualTo(2);
        }
    }

    @Test
    @DisplayName("a kill switch and a venue-wide state change sent again with their id change nothing")
    void aKillSwitchAndAStateChangeSentAgainChangeNothing() {
        try (SpikeCluster one = shard("venue-kill-a", A, 0); SpikeCluster two = shard("venue-kill-b", B, 1)) {
            ShardedClusterTransport venue = venue(one, two);
            long kill = VenueCommandIds.of(PRODUCER, 1);
            sendToEvery(venue, killSwitch(kill));
            long afterBlock = rest(venue, A, TimeInForce.GTC); // landed after the block (a gateway sweeps it)
            sendToEvery(venue, killSwitch(kill)); // its id again
            long halt = VenueCommandIds.of(PRODUCER, 2);
            sendToEvery(venue, haltAll(halt));
            venue.send(resume(A)); // resumes are not venue commands
            venue.send(resume(B));
            sendToEvery(venue, haltAll(halt)); // its id again: the instruments stay resumed
            long probe = rest(venue, A, TimeInForce.GTC);
            awaitNew(venue, probe);
            SpikeCluster.await(() -> events.stream().filter(e -> e.eventType() == EventType.STATE_ACK.wireValue())
                    .count() >= 2, TIMEOUT, () -> drain(venue), "both shards' records of the halt");
            SpikeCluster.pause(300);
            drain(venue);
            venue.close();

            assertThat(cancels(afterBlock)).as("the repeat cancelled nothing").isZero();
            assertThat(events.stream().filter(e -> e.eventType() == EventType.KILL_SWITCH_ACK.wireValue()))
                    .as("one record of the kill switch in each shard").hasSize(2);
            assertThat(events.stream().filter(e -> e.eventType() == EventType.STATE_ACK.wireValue()))
                    .as("one record of the halt in each shard").hasSize(2);
        }
    }

    private SpikeCluster shard(final String name, final int instrument, final int shard) {
        SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir(name), 3,
                new SpikeVenue(new int[] {instrument}, 1 << 10, shard), "backoff", 2_000, 1 << 14);
        cluster.awaitLeader(TIMEOUT);
        return cluster;
    }

    private static ShardedClusterTransport venue(final SpikeCluster one, final SpikeCluster two) {
        return new ShardedClusterTransport(new ClusterSessionTransport[] {connect(one), connect(two)},
                new int[] {0, 0, 1});
    }

    private static ClusterSessionTransport connect(final SpikeCluster cluster) {
        return ClusterSessionTransport.connect(cluster.clientAeron(), cluster.clientAeronDirectory(),
                cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0", cluster.outputChannel(),
                ClusterProtocol.OUTPUT_STREAM_ID, PRODUCER, Duration.ofMillis(2_000).toNanos());
    }

    /// Offers a venue command to every shard, in shard order, as the gateway's sender does.
    private void sendToEvery(final ShardedClusterTransport venue, final MatchingCommand command) {
        for (int shard = 0; shard < venue.shardCount(); shard++) {
            offer(venue, shard, command);
        }
    }

    private void offer(final ShardedClusterTransport venue, final int shard, final MatchingCommand command) {
        SpikeCluster.await(() -> venue.shard(shard).offer(command) == ClusterSessionTransport.OFFERED, TIMEOUT,
                () -> drain(venue), "the outbox takes the command");
    }

    private long rest(final ShardedClusterTransport venue, final int instrument, final TimeInForce tif) {
        long orderId = nextOrderId++;
        MutableMatchingCommand order = new MutableMatchingCommand().commandType(CommandType.NEW_ORDER.wireValue())
                .sessionId(1).instrumentId(instrument).orderId(orderId).side(0)
                .orderType(OrderType.LIMIT.wireValue()).price(90 + orderId).quantity(10).timeInForce(tif.wireValue())
                .accountId(7).firmId(1).clOrdId("");
        assertThat(venue.send(order)).isTrue();
        awaitNew(venue, orderId);
        return orderId;
    }

    private void awaitNew(final ShardedClusterTransport venue, final long orderId) {
        SpikeCluster.await(() -> events.stream().anyMatch(e -> EventType.isExecutionReport(e.eventType())
                && e.orderId() == orderId && e.execType() == ExecType.NEW.wireValue()), TIMEOUT,
                () -> drain(venue), "order " + orderId + " acknowledged");
    }

    private void awaitCancelled(final ShardedClusterTransport venue, final long orderId) {
        SpikeCluster.await(() -> cancels(orderId) > 0, TIMEOUT, () -> drain(venue), "order " + orderId + " cancelled");
        SpikeCluster.pause(300);
        drain(venue);
    }

    private void awaitDayClosed(final ShardedClusterTransport venue, final int count) {
        SpikeCluster.await(() -> events.stream().filter(e -> e.eventType() == EventType.DAY_CLOSED.wireValue())
                .count() >= count, TIMEOUT, () -> drain(venue), count + " answers to the closes");
        SpikeCluster.pause(300);
        drain(venue);
    }

    private void drain(final ShardedClusterTransport venue) {
        MatchingEvent event;
        while ((event = venue.poll()) != null) {
            if (event.streamEventId() == 0L || seen.add(event.logIncarnation() + ":" + event.streamEventId())) {
                events.add(copy(event));
            }
        }
    }

    private long cancels(final long orderId) {
        return events.stream().filter(e -> EventType.isExecutionReport(e.eventType()) && e.orderId() == orderId
                && e.execType() == ExecType.CANCELLED.wireValue()).count();
    }

    private long dayClosed(final int outcome) {
        return events.stream().filter(e -> e.eventType() == EventType.DAY_CLOSED.wireValue()
                && e.execType() == outcome).count();
    }

    private static MatchingEvent copy(final MatchingEvent event) {
        return new com.soliscode.market.transport.inprocess.MutableMatchingEvent().eventType(event.eventType())
                .orderId(event.orderId()).execType(event.execType()).fillPrice(event.fillPrice())
                .fillQuantity(event.fillQuantity()).fillId(event.fillId()).clOrdId("");
    }

    private static MutableMatchingCommand closeDay(final long date, final long id) {
        return new MutableMatchingCommand().commandType(CommandType.CLOSE_DAY.wireValue()).instrumentId(-1)
                .price(date).orderId(id).clOrdId("");
    }

    private static MutableMatchingCommand killSwitch(final long id) {
        return new MutableMatchingCommand().commandType(CommandType.KILL_SWITCH_ACCOUNT.wireValue())
                .instrumentId(-1).accountId(7).orderId(id).clOrdId("");
    }

    private static MutableMatchingCommand haltAll(final long id) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue()).instrumentId(-1)
                .quantity(TradingState.HALTED.wireValue()).displayQuantity(1L).orderId(id).clOrdId("");
    }

    private static MutableMatchingCommand resume(final int instrument) {
        return new MutableMatchingCommand().commandType(CommandType.STATE_TRANSITION.wireValue())
                .instrumentId(instrument).quantity(TradingState.CONTINUOUS.wireValue()).displayQuantity(1L)
                .clOrdId("");
    }
}
