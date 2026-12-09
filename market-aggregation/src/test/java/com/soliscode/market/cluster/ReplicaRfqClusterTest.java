/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.OutputFollower;
import com.soliscode.market.aggregation.Replica;
import com.soliscode.market.aggregation.ReplicaSettings;
import com.soliscode.market.aggregation.RfqOutput;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.aggregation.Totals;
import com.soliscode.market.aggregation.TotalsProtocol;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.VenueCommandIds;

import static com.soliscode.market.cluster.RfqClusterFixtures.FIRM_DEALER;
import static com.soliscode.market.cluster.RfqClusterFixtures.FIRM_REQUESTER;
import static com.soliscode.market.cluster.RfqClusterFixtures.INSTRUMENT;
import static com.soliscode.market.cluster.RfqClusterFixtures.OFFER;
import static com.soliscode.market.cluster.RfqClusterFixtures.QTY;
import static com.soliscode.market.cluster.RfqClusterFixtures.hit;
import static com.soliscode.market.cluster.RfqClusterFixtures.logon;
import static com.soliscode.market.cluster.RfqClusterFixtures.pass;
import static com.soliscode.market.cluster.RfqClusterFixtures.quote;
import static com.soliscode.market.cluster.RfqClusterFixtures.request;
import static com.soliscode.market.cluster.RfqClusterFixtures.session;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0617 (ADR 067, section 10): an aggregation replica beside a matching shard and a real one-member RFQ cluster.
/// It counts each RFQ trade leg into its totals under RFQ's producer slot with the leg's notional basis, an
/// `EOD_CUT` ends RFQ's slot's day, its checkpoint holds RFQ's place, and a restart from that checkpoint repeats
/// nothing; its publication to a gateway carries no RFQ row.
///
/// The test is in this package, in `market-aggregation`'s tests, for the cluster fixtures that it shares with
/// `market-cluster`'s tests.
@Tag("integration")
class ReplicaRfqClusterTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final long HEARTBEAT_TIMEOUT_MS = 2_000L;
    private static final int GATEWAY_1 = 1;
    private static final int GATEWAY_2 = 2;
    private static final int REQUESTER = session(GATEWAY_1, 1);
    private static final int DEALER = session(GATEWAY_2, 1);
    private static final NotionalBasis BASIS = new NotionalBasis(PriceBasis.PER_UNIT, 10L);
    private static final long DATE = 20_261_209L;

    @Test
    @DisplayName("RFQ's legs counted under producer 0 with their basis, its cut ending its day, its place "
            + "checkpointed, and a restart from it repeating nothing")
    void rfqTradesInTheReplicasTotals() {
        Path dir = SpikeCluster.workDir("t0617-replica-rfq");
        org.agrona.IoUtil.delete(dir.toFile(), true);
        int rfqBase = SpikeCluster.freePortBlock(30);
        ShardMember.Spec spec = new ShardMember.Spec(0, List.of(SpikeCluster.host()), rfqBase,
                dir.resolve("rfq").toFile(), true, "backoff", HEARTBEAT_TIMEOUT_MS);
        RfqClusteredService service = new RfqClusteredService(RfqClusterFixtures.engineFactory(timers -> { }),
                endpoint(rfqBase + 11), List.of(), ClusterProtocol.OUTPUT_STREAM_ID, 1 << 10);
        List<RfqEvent> events = new CopyOnWriteArrayList<>();
        try (SpikeCluster matching = new SpikeCluster(dir.resolve("shard"), 1, new SpikeVenue(5, 1 << 10),
                "backoff", HEARTBEAT_TIMEOUT_MS, 1 << 10);
                RfqClusterMember member = RfqClusterMember.launch(spec, service);
                ShardClient<RfqCommand> requester = client(matching, spec, GATEWAY_1);
                ShardClient<RfqCommand> dealer = client(matching, spec, GATEWAY_2);
                RfqOutput watch = new RfqOutput(RfqOutput.settings(List.of(SpikeCluster.host()), rfqBase,
                        matching.clientAeronDirectory(), SpikeCluster.host() + ":" + (rfqBase + 16),
                        SpikeCluster.host() + ":0", SpikeCluster.host() + ":0"), OutputFollower.Rules.FROM_THE_FIRST,
                        (place, event) -> events.add(event), "test-rfq-watch")) {
            Flow flow = new Flow(requester, dealer, events);
            watch.start();
            flow.acked(dealer, logon(DEALER, "DLR-A", true, FIRM_DEALER), "the dealer's logon");
            flow.acked(requester, logon(REQUESTER, "BUY-SIDE", false, FIRM_REQUESTER), "the requester's logon");
            flow.trade(1);

            ReplicaSettings settings = settings(dir.resolve("replica"), matching, rfqBase);
            Map<String, Totals.Values> afterCut;
            Replica replica = new Replica(settings);
            replica.start();
            try {
                long lastTrade = flow.last(RfqEvent.TRADE_EXECUTED).recordNumber();
                awaitRfq(replica, lastTrade, flow);
                Map<String, Totals.Values> traded = totals(replica);
                long notional = BASIS.notional(QTY, OFFER);
                assertThat(notional).as("the request's basis").isEqualTo(10L * NotionalBasis.DEFAULT
                        .notional(QTY, OFFER));
                assertThat(flow.last(RfqEvent.TRADE_EXECUTED).multiplier()).isEqualTo(10L);
                assertThat(traded).containsExactly(
                        Map.entry("P 0/" + INSTRUMENT + "/0", new Totals.Values(QTY, QTY)),
                        Map.entry("V 0/" + INSTRUMENT + "/0/1", new Totals.Values(2 * QTY, 2 * notional)));
                assertThat(published(replica)).as("a gateway's publication carries no RFQ row").isEmpty();

                flow.acked(requester, RfqClusterFixtures.cut(DATE, VenueCommandIds.of(GATEWAY_1, 1L)), "the cut");
                flow.await(e -> e.eventType() == RfqEvent.EOD_CUT, "the cut's marker");
                awaitRfq(replica, flow.last(RfqEvent.EOD_CUT).recordNumber(), flow);
                afterCut = totals(replica);
                assertThat(afterCut).as("RFQ's day ended; its positions stay").containsExactly(
                        Map.entry("P 0/" + INSTRUMENT + "/0", new Totals.Values(QTY, QTY)));
                replica.checkpointNow();
                SpikeCluster.await(() -> replica.checkpoints() >= 1, TIMEOUT, flow.work, "the checkpoint");
                assertThat(replica.rfqFailure()).isNull();
            } finally {
                replica.close();
            }

            Replica again = new Replica(settings);
            assertThat(again.rfqPlace()).as("RFQ's place from the checkpoint")
                    .isNotNull().matches(p -> p.recordNumber() >= flow.last(RfqEvent.EOD_CUT).recordNumber());
            again.start();
            try {
                flow.trade(2);
                awaitRfq(again, flow.last(RfqEvent.TRADE_EXECUTED).recordNumber(), flow);
                long notional = BASIS.notional(QTY, OFFER);
                assertThat(totals(again)).as("the second trade alone added: nothing before the place again")
                        .containsExactly(
                                Map.entry("P 0/" + INSTRUMENT + "/0", new Totals.Values(2 * QTY, 2 * QTY)),
                                Map.entry("V 0/" + INSTRUMENT + "/0/1", new Totals.Values(2 * QTY, 2 * notional)));
                assertThat(again.stoppedBecause()).isNull();
                assertThat(again.rfqFailure()).isNull();
            } finally {
                again.close();
            }
        }
    }

    private static String endpoint(final int port) {
        return "aeron:udp?endpoint=" + SpikeCluster.host() + ":" + port;
    }

    private static ShardClient<RfqCommand> client(final SpikeCluster matching, final ShardMember.Spec spec,
            final int producer) {
        return ShardClient.connect(matching.clientAeronDirectory(), spec.ingressEndpoints(), endpoint(0),
                4290 + producer, new RfqCommandWriter(), producer, 1 << 6,
                Duration.ofMillis(HEARTBEAT_TIMEOUT_MS).toNanos(), (request, outcome, command) -> { });
    }

    private static ReplicaSettings settings(final Path dir, final SpikeCluster matching, final int rfqBase) {
        return new ReplicaSettings(dir, List.of(new ShardSource(List.of(SpikeCluster.host()), matching.basePort())),
                Duration.ofHours(1), Duration.ofMillis(20), Duration.ofHours(24), matching.clientAeronDirectory(),
                SpikeCluster.host() + ":" + matching.sparePort(0), SpikeCluster.host() + ":0",
                SpikeCluster.host() + ":0", null, List.of(), null)
                .withRfqOutput(RfqOutput.settings(List.of(SpikeCluster.host()), rfqBase,
                        matching.clientAeronDirectory(), SpikeCluster.host() + ":" + (rfqBase + 15),
                        SpikeCluster.host() + ":0", SpikeCluster.host() + ":0"));
    }

    private static void awaitRfq(final Replica replica, final long recordNumber, final Flow flow) {
        SpikeCluster.await(() -> {
            assertThat(replica.stoppedBecause()).as("the replica stopped").isNull();
            assertThat(replica.rfqFailure()).as("RFQ's reader stopped").isNull();
            var place = replica.rfqPlace();
            return place != null && place.recordNumber() >= recordNumber;
        }, TIMEOUT, flow.work, "the replica to apply RFQ's record " + recordNumber);
    }

    /// The replica's positions and daily volumes, by a readable key.
    private static Map<String, Totals.Values> totals(final Replica replica) {
        Map<String, Totals.Values> rows = new TreeMap<>();
        assertThat(replica.inspect(state -> {
            state.totals().positions().forEach((key, values) -> rows.put("P " + key.account() + "/"
                    + key.instrument() + "/" + key.producer(), values));
            state.totals().volumes().forEach((key, values) -> rows.put("V " + key.account() + "/"
                    + key.instrument() + "/" + key.producer() + "/" + key.shard(), values));
            assertThat(state.totals().firms()).isEmpty();
        }, TIMEOUT.toNanos())).isTrue();
        return rows;
    }

    /// The rows of a whole publication to gateway 1.
    private static List<Object> published(final Replica replica) {
        List<Object> rows = new CopyOnWriteArrayList<>();
        assertThat(replica.inspect(state -> {
            TotalsProtocol.Body body = TotalsProtocol.readBody(wholeBody(state));
            rows.addAll(body.positions());
            rows.addAll(body.volumes());
            rows.addAll(body.firms());
        }, TIMEOUT.toNanos())).isTrue();
        return rows;
    }

    private static byte[] wholeBody(final com.soliscode.market.aggregation.OrderRecords state) {
        TotalsProtocol.Snapshot snapshot = new TotalsProtocol.Snapshot(true, false, new long[1], new long[1],
                state.totals().firms().entrySet().stream()
                        .map(e -> new TotalsProtocol.FirmRow(e.getKey(), e.getValue())).toList(),
                state.totals().positions().entrySet().stream()
                        .map(e -> new TotalsProtocol.PositionRow(e.getKey(), e.getValue())).toList(),
                state.totals().volumes().entrySet().stream()
                        .map(e -> new TotalsProtocol.VolumeRow(e.getKey(), e.getValue())).toList());
        assertThat(snapshot.positions()).as("the replica holds RFQ's rows").isNotEmpty();
        return snapshot.bodyFor(GATEWAY_1);
    }

    /// The two gateways' clients and the RFQ events seen.
    private static final class Flow {
        final Runnable work;
        private final ShardClient<RfqCommand> requester;
        private final ShardClient<RfqCommand> dealer;
        private final List<RfqEvent> events;

        Flow(final ShardClient<RfqCommand> requesterArg, final ShardClient<RfqCommand> dealerArg,
                final List<RfqEvent> eventsArg) {
            this.requester = requesterArg;
            this.dealer = dealerArg;
            this.events = eventsArg;
            this.work = () -> {
                requester.poll();
                dealer.poll();
            };
        }

        void acked(final ShardClient<RfqCommand> client, final RfqCommand command, final String what) {
            SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, work, "room for " + what);
            SpikeCluster.await(() -> requester.unacknowledged() == 0 && dealer.unacknowledged() == 0, TIMEOUT, work,
                    what);
        }

        RfqEvent await(final Predicate<RfqEvent> wanted, final String what) {
            SpikeCluster.await(() -> events.stream().anyMatch(wanted), TIMEOUT, work, what);
            return events.stream().filter(wanted).findFirst().orElseThrow();
        }

        RfqEvent last(final int type) {
            RfqEvent found = null;
            for (final RfqEvent event : events) {
                if (event.eventType() == type) {
                    found = event;
                }
            }
            assertThat(found).as("an event of type " + type).isNotNull();
            return found;
        }

        long count(final int type) {
            return events.stream().filter(e -> e.eventType() == type).count();
        }

        /// The `n`th RFQ: a request with the test's basis, a quote, its selection and the risk answer; both legs.
        void trade(final int n) {
            acked(requester, request(REQUESTER, false, 60_000L, BASIS), "request " + n);
            SpikeCluster.await(() -> count(RfqEvent.REQUEST_ACCEPTED) >= n, TIMEOUT, work,
                    "request " + n + " accepted");
            long rfqId = last(RfqEvent.REQUEST_ACCEPTED).rfqId();
            acked(dealer, quote(rfqId, DEALER, OFFER), "quote " + n);
            long quoteId = await(e -> e.eventType() == RfqEvent.QUOTE_STATUS && e.rfqId() == rfqId
                    && e.quoteId() != 0L, "quote " + n + " taken").quoteId();
            acked(requester, hit(rfqId, REQUESTER, quoteId), "selection " + n);
            long checkId = await(e -> e.eventType() == RfqEvent.RISK_CHECK && e.rfqId() == rfqId,
                    "risk check " + n).checkId();
            acked(requester, pass(checkId), "risk answer " + n);
            SpikeCluster.await(() -> count(RfqEvent.TRADE_EXECUTED) >= 2L * n, TIMEOUT, work, "trade " + n);
        }
    }
}
