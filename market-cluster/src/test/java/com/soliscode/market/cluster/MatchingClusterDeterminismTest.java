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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.MatchingCommand;
import com.soliscode.market.api.MatchingEvent;
import com.soliscode.market.matching.CollarReference;
import com.soliscode.market.matching.MarketOrderPriceProtection;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 041 spike — replay determinism: three members that apply the same log hold byte-identical
/// state (timestamps included, not the canonical form), after a run with auctions, pegs, stops,
/// icebergs, transitions, a kill switch and a collar change sent through the log; and the output
/// stream reaches its consumer whole, once and in order.
@Tag("cluster-spike")
class MatchingClusterDeterminismTest {

    private static final Logger LOG = LoggerFactory.getLogger(MatchingClusterDeterminismTest.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final int RANDOM_COMMANDS = 20_000;

    @Test
    @DisplayName("three members applying the same log hold identical state")
    void threeMembersApplyingTheSameLogHoldIdenticalState() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("determinism"), 3,
                new SpikeVenue(4, 1 << 15), "backoff", 2_000, 1 << 16)) {
            cluster.awaitLeader(TIMEOUT);
            List<long[]> outcomes = new ArrayList<>();
            ClusterCommandClient client = cluster.client(1, (request, outcome, command) ->
                    outcomes.add(new long[] {request, outcome, command}));
            long[] delivered = {0};
            OutputStreamReader<MatchingEvent> reader = new OutputStreamReader<>(cluster.clientAeron(),
                    cluster.outputChannel(),
                    SpikeCluster.OUTPUT_STREAM_ID, new MatchingEventReader(), (eventNumber, command,
                            event) -> delivered[0]++,
                    client::requestReplay);
            Runnable work = () -> {
                client.poll();
                reader.poll(256);
            };

            for (final MatchingCommand command : SpikeWorkload.scripted()) {
                send(client, command, work);
            }
            sendCollar(client, work);
            SpikeWorkload.RandomFlow flow = new SpikeWorkload.RandomFlow(41, 4);
            for (int i = 0; i < RANDOM_COMMANDS; i++) {
                send(client, flow.next(), work);
            }
            long requests = client.requestNumber();
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, work, "every request acknowledged");
            int leader = cluster.awaitLeader(TIMEOUT);
            long events = cluster.service(leader).eventNumber();
            SpikeCluster.await(() -> reader.lastEventNumber() == events, TIMEOUT, work, "every event delivered");

            assertThat(client.requestDigest()).isTrue();
            long commands = cluster.service(leader).commandNumber();
            SpikeCluster.await(() -> cluster.running().stream()
                    .allMatch(i -> cluster.service(i).digestCommandNumber() == commands), TIMEOUT, work,
                    "every member's digest");
            List<Long> digests = cluster.running().stream().map(i -> cluster.service(i).stateDigest()).toList();
            LOG.info("Determinism: {} requests, {} commands, {} events; digests {}", requests, commands, events,
                    digests.stream().map(Long::toHexString).toList());

            assertThat(outcomes).as("every request applied once").hasSize((int) requests)
                    .allMatch(o -> o[1] == ClusterProtocol.APPLIED);
            assertThat(commands).as("one command number per request, after the incarnation's and the epoch's grant")
                    .isEqualTo(requests + 2);
            // T-0511: the log's first record is its incarnation's, which is not an event. T-0543: the
            // second is the producer's fence record, which is none either.
            assertThat(delivered[0]).as("events delivered, once each").isEqualTo(events - 2);
            LOG.info("Output stream: {} gaps recovered by replay, {} duplicates dropped, {} leader offers given up",
                    reader.gaps(), reader.duplicates(), cluster.service(leader).outputOfferFailures());
            assertThat(digests).as("the members' state digests").hasSize(3).doesNotContain(0L);
            assertThat(digests.stream().distinct()).as("identical state on every member").hasSize(1);
            client.close();
            reader.close();
        }
    }

    static void send(final ClusterCommandClient client, final MatchingCommand command, final Runnable work) {
        while (client.send(command) < 0) {
            work.run();
        }
        work.run();
    }

    private static void sendCollar(final ClusterCommandClient client, final Runnable work) {
        while (client.sendCollar(MarketOrderPriceProtection.COLLAR.ordinal(), 200,
                CollarReference.BEST_OPPOSITE.ordinal()) < 0) {
            work.run();
        }
    }
}
