/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.CommandType;
import com.soliscode.market.api.OrderType;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// T-0543 (ADR 056, section 1) — the shard gives the epoch, and the grant is the fence, on a real
/// cluster: the old process of a producer still runs when its successor opens, an idle one learns
/// that it is fenced from the output, a fence record is judged by its epoch once the client knows
/// its own, a request for an epoch that is lost is made again, a process that sends no numbered
/// request opens none, and a log whose incarnation changes under a producer.
@Tag("cluster-spike")
class ClusterEpochFenceTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final int PRODUCER = 7;
    private static final int RESEND_MS = 2_000;

    @Test
    @DisplayName("the old process still runs when its successor opens: nothing more of it is applied, and it stops")
    void theOldProcessIsFencedWhileItStillRuns() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-running"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            List<Integer> oldOutcomes = new ArrayList<>();
            List<ClusterCommandClient.Fenced> told = new ArrayList<>();
            ClusterCommandClient old = cluster.client(PRODUCER, (request, outcome, command) ->
                    oldOutcomes.add(outcome));
            old.onFenced(told::add);
            for (int i = 1; i <= 5; i++) {
                assertThat(old.send(order(i))).isEqualTo(i);
            }
            SpikeCluster.await(() -> old.unacknowledged() == 0, TIMEOUT, old::poll, "the old process's orders");
            assertThat(oldOutcomes).hasSize(5).containsOnly(ClusterProtocol.APPLIED);
            long appliedRecords = service.eventNumber();
            long appliedCommands = service.commandNumber();
            assertThat(appliedCommands).as("the incarnation, the old process's grant and its five orders")
                    .isEqualTo(7L);

            // The successor opens its epoch. The old process is not stopped, and is told nothing.
            List<Integer> newOutcomes = new ArrayList<>();
            ClusterCommandClient successor = cluster.client(PRODUCER, (request, outcome, command) ->
                    newOutcomes.add(outcome));
            successor.openEpoch();
            SpikeCluster.await(() -> successor.epoch() != 0, TIMEOUT, successor::poll, "the successor's epoch");
            assertThat(successor.epoch()).as("the shard gave a higher epoch").isGreaterThan(old.epoch());
            assertThat(successor.fenceRecord()).as("every record of the old process's applied requests is "
                    + "numbered below the successor's fence record").isEqualTo(appliedRecords + 1);
            assertThat(kindOf(service, successor.fenceRecord())).isEqualTo(ClusterProtocol.OUT_FENCE);
            assertThat(service.commandNumber()).as("the grant").isEqualTo(appliedCommands + 1);
            assertThat(old.fenced()).as("it has sent nothing since, and reads no output").isFalse();

            // The old process sends on.
            oldOutcomes.clear();
            for (int i = 6; i <= 9; i++) {
                assertThat(old.send(order(i))).as("kept in its outbox").isEqualTo(i);
            }
            SpikeCluster.await(old::fenced, TIMEOUT, old::poll, "the old process to be told");
            assertThat(oldOutcomes).as("it is told that its epoch is stale").isNotEmpty()
                    .containsOnly(ClusterProtocol.STALE_EPOCH);
            assertThat(told).containsExactly(ClusterCommandClient.Fenced.NEWER_EPOCH);
            assertThat(old.send(order(10))).as("a fenced client keeps no request").isEqualTo(
                    ClusterCommandClient.FENCED);
            assertThat(old.sendAlive()).isEqualTo(ClusterCommandClient.FENCED);
            assertThat(old.sendSession(true, 1, "SENDER", 0L)).isEqualTo(ClusterCommandClient.FENCED);
            assertThat(old.sendSuspendedEnd(1L, ClusterProtocol.END_EXPIRED, "", 0L)).isEqualTo(
                    ClusterCommandClient.FENCED);
            assertThat(old.sendCollar(1, 250, 0)).isEqualTo(ClusterCommandClient.FENCED);
            assertThat(old.unacknowledged()).as("the four that it sent stay unacknowledged").isEqualTo(4L);

            // It does not send its outbox again: longer than its resend interval, nothing leaves it.
            // Nor does it add an alive entry to its outbox, though it is set to say that it is alive.
            long resends = old.resends();
            long kept = old.requestNumber();
            old.aliveEvery(Duration.ofMillis(100).toNanos());
            long until = System.nanoTime() + Duration.ofMillis(RESEND_MS + 1_500).toNanos();
            while (System.nanoTime() < until) {
                old.poll();
                successor.poll();
            }
            assertThat(old.resends()).as("requests sent again after it was fenced").isEqualTo(resends);
            assertThat(old.requestNumber()).as("a fenced client's alive entry is not kept").isEqualTo(kept);
            assertThat(old.unacknowledged()).isEqualTo(4L);
            assertThat(oldOutcomes).as("and so no refusal but those of the four requests that it had sent")
                    .hasSizeLessThanOrEqualTo(4);
            assertThat(told).as("its listener ran once").hasSize(1);
            old.openEpoch();
            old.poll();
            assertThat(old.epoch()).as("a fenced client asks for no new epoch").isLessThan(successor.epoch());

            // None of its later requests was applied.
            assertThat(service.commandNumber()).as("no command number since the grant").isEqualTo(appliedCommands + 1);
            assertThat(service.eventNumber()).as("no record after the fence record").isEqualTo(
                    successor.fenceRecord());

            // The successor's requests are.
            assertThat(successor.send(order(20))).isEqualTo(1L);
            SpikeCluster.await(() -> successor.unacknowledged() == 0, TIMEOUT, successor::poll, "its order");
            assertThat(newOutcomes).containsExactly(ClusterProtocol.APPLIED);
            assertThat(successor.fenced()).isFalse();
            for (final int member : cluster.running()) {
                SpikeCluster.await(() -> cluster.service(member).commandNumber() == appliedCommands + 2, TIMEOUT,
                        successor::poll, "member " + member + " to apply the same");
            }
            old.close();
            successor.close();
        }
    }

    @Test
    @DisplayName("an idle fenced process learns it from the output: its successor's fence record alone")
    void anIdleFencedProcessLearnsItFromTheOutput() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-idle"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            List<ClusterCommandClient.Fenced> told = new ArrayList<>();
            try (ClusterSessionTransport first = transport(cluster, PRODUCER);
                    ClusterSessionTransport second = transport(cluster, PRODUCER)) {
                first.onFenced(told::add);
                Runnable work = () -> {
                    drain(first);
                    drain(second);
                };
                int firstEpoch = first.openEpoch(TIMEOUT.toNanos());
                assertThat(first.epoch()).isEqualTo(firstEpoch);
                assertThat(first.fenceRecord()).isPositive();
                assertThat(first.send(order(1))).isTrue();
                SpikeCluster.await(() -> first.unacknowledged() == 0
                        && first.drainedThrough(cluster.service(leader).eventNumber()), TIMEOUT, work,
                        "the first process's order, and the output up to it");
                long sent = first.requestNumber();
                assertThat(first.fenced()).isFalse();

                // The second process of the producer opens. The first sends nothing: it only reads.
                int secondEpoch = second.openEpoch(TIMEOUT.toNanos());
                assertThat(secondEpoch).isGreaterThan(firstEpoch);
                assertThat(second.fenceRecord()).isGreaterThan(first.fenceRecord());
                SpikeCluster.await(first::fenced, TIMEOUT, work, "the first process to read the fence record");

                assertThat(told).containsExactly(ClusterCommandClient.Fenced.NEWER_EPOCH);
                assertThat(first.requestNumber()).as("it learnt it without sending anything").isEqualTo(sent);
                assertThat(first.send(order(2))).as("a fenced transport sends nothing").isFalse();
                assertThat(first.send(order(2), 5L)).isFalse();
                assertThat(first.sendSession(true, 1, "SENDER", 0L)).isFalse();
                assertThat(first.sendSuspendedEnd(1, 1L, ClusterProtocol.END_EXPIRED, "", 0L)).isFalse();
                assertThat(first.requestNumber()).isEqualTo(sent);
                assertThatThrownBy(() -> first.openEpoch(Duration.ofSeconds(1).toNanos()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("fenced");

                // The second read the first's fence record too, an earlier start's: it is not fenced by
                // it, nor by its own.
                SpikeCluster.await(() -> second.drainedThrough(second.fenceRecord()), TIMEOUT, work,
                        "the second process to read its own fence record");
                assertThat(second.fenced()).isFalse();
                assertThat(second.send(order(3))).isTrue();
                SpikeCluster.await(() -> second.unacknowledged() == 0, TIMEOUT, work, "the second process's order");
                assertThat(told).hasSize(1);
            }
        }
    }

    @Test
    @DisplayName("a fence record is judged by its epoch, and only once the client knows its own")
    void aFenceRecordIsJudgedOnceTheClientKnowsItsOwnEpoch() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-records"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            ClusterCommandClient earlier = cluster.client(PRODUCER, (request, outcome, command) -> { });
            earlier.openEpoch();
            SpikeCluster.await(() -> earlier.epoch() != 0, TIMEOUT, earlier::poll, "an earlier start's epoch");

            // A fence record of an earlier start, read while opening: kept, and judged at the grant.
            List<ClusterCommandClient.Fenced> told = new ArrayList<>();
            List<Integer> outcomes = new ArrayList<>();
            ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) ->
                    outcomes.add(outcome));
            client.onFenced(told::add);
            client.fenceRecordSeen(PRODUCER, earlier.epoch());
            client.fenceRecordSeen(PRODUCER + 1, Integer.MAX_VALUE); // another producer's: never this one's matter
            // A grant that answers no request of this client (another token) is not used.
            client.openEpoch();
            UnsafeBuffer stray = new UnsafeBuffer(new byte[ClusterProtocol.GRANT_LENGTH]);
            stray.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.EPOCH_GRANT));
            stray.putInt(ClusterProtocol.PRODUCER_OFFSET, PRODUCER);
            stray.putInt(ClusterProtocol.EPOCH_OFFSET, 77);
            stray.putLong(ClusterProtocol.REQUEST_OFFSET, 0x5EEDL);
            stray.putLong(ClusterProtocol.GRANT_RECORD_OFFSET, 9L);
            client.onEgress(stray, 0);
            assertThat(client.epoch()).as("the answer to another request").isZero();
            client.fenceRecordSeen(PRODUCER, earlier.epoch()); // read again while the request is out
            SpikeCluster.await(() -> client.epoch() != 0, TIMEOUT, client::poll, "the client's epoch");
            int own = client.epoch();
            assertThat(own).isGreaterThan(earlier.epoch());
            assertThat(client.fenced()).as("a lower epoch read before the grant does not fence").isFalse();

            // After the grant: its own record, an earlier one and another producer's do not fence.
            client.fenceRecordSeen(PRODUCER, own);
            client.fenceRecordSeen(PRODUCER, earlier.epoch());
            client.fenceRecordSeen(PRODUCER + 1, own + 1_000);
            assertThat(client.fenced()).isFalse();
            assertThat(client.send(order(1))).isEqualTo(1L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "its order");
            assertThat(outcomes).containsExactly(ClusterProtocol.APPLIED);

            // Another process's fence record that arrives before the client's own answer: the late
            // client's request is in the log, another process opens after it, and the late client
            // reads that process's fence record before it reads its own grant.
            List<ClusterCommandClient.Fenced> lateTold = new ArrayList<>();
            ClusterCommandClient late = cluster.client(PRODUCER, (request, outcome, command) -> { });
            late.onFenced(lateTold::add);
            SpikeCluster.await(() -> late.incarnation() != 0L, TIMEOUT, late::poll, "the shard's incarnation");
            long grants = service.commandNumber();
            late.openEpoch();
            SpikeCluster.await(() -> {
                if (service.commandNumber() > grants) {
                    return true;
                }
                late.poll(); // sends the request; its answer is not read once the grant is seen in the log
                long wait = System.nanoTime() + 600_000_000L;
                while (service.commandNumber() == grants && System.nanoTime() < wait) {
                    Thread.onSpinWait();
                }
                return service.commandNumber() > grants;
            }, TIMEOUT, () -> { }, "the late client's request in the log");
            boolean answerUnread = late.epoch() == 0;
            ClusterCommandClient other = cluster.client(PRODUCER, (request, outcome, command) -> { });
            other.openEpoch();
            SpikeCluster.await(() -> other.epoch() != 0, TIMEOUT, other::poll, "the other process's epoch");
            late.fenceRecordSeen(PRODUCER, other.epoch());
            if (answerUnread) {
                assertThat(late.fenced()).as("not judged before its own answer").isFalse();
                assertThat(lateTold).isEmpty();
            }
            SpikeCluster.await(late::fenced, TIMEOUT, late::poll, "the late client's own answer");
            assertThat(late.epoch()).as("its own epoch was given before the other's").isPositive()
                    .isLessThan(other.epoch());
            assertThat(lateTold).as("fenced at the grant").containsExactly(ClusterCommandClient.Fenced.NEWER_EPOCH);
            assertThat(late.send(order(2))).isEqualTo(ClusterCommandClient.FENCED);

            // A higher epoch after the grant fences at once.
            assertThat(client.fenced()).isFalse();
            client.fenceRecordSeen(PRODUCER, other.epoch());
            assertThat(client.fenced()).isTrue();
            assertThat(told).containsExactly(ClusterCommandClient.Fenced.NEWER_EPOCH);
            client.fenceRecordSeen(PRODUCER, other.epoch() + 1);
            assertThat(told).as("told once").hasSize(1);
            earlier.close();
            client.close();
            late.close();
            other.close();
        }
    }

    @Test
    @DisplayName("a request for an epoch that is lost with its leader is made again, and the grant's epoch is used")
    void aLostRequestForAnEpochIsMadeAgain() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-lost"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            List<Integer> outcomes = new ArrayList<>();
            ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) ->
                    outcomes.add(outcome));
            SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, client::poll, "the shard's incarnation");

            // The leader is gone when the client asks: the request, and so its answer, is lost.
            cluster.stop(leader);
            client.openEpoch();
            client.poll();
            assertThat(client.epoch()).isZero();
            assertThat(client.send(order(1))).as("kept until the epoch is given").isEqualTo(1L);
            assertThat(client.send(order(2))).isEqualTo(2L);

            SpikeCluster.await(() -> client.epoch() != 0, TIMEOUT, client::poll, "the request made again");
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the orders");
            assertThat(outcomes).containsExactly(ClusterProtocol.APPLIED, ClusterProtocol.APPLIED);
            int now = cluster.awaitLeader(TIMEOUT);
            assertThat(now).isNotEqualTo(leader);

            // The client uses the latest grant: the last fence record of its producer.
            MatchingClusteredService service = cluster.service(now);
            UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
            long lastFence = 0L;
            int lastEpoch = 0;
            int fences = 0;
            for (long number = 1; number <= service.eventNumber(); number++) {
                service.outputRecord(number, record);
                if (ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)) == ClusterProtocol.OUT_FENCE
                        && record.getInt(ClusterProtocol.OUT_BODY_OFFSET) == PRODUCER) {
                    fences++;
                    lastFence = number;
                    lastEpoch = record.getInt(ClusterProtocol.OUT_BODY_OFFSET + Integer.BYTES);
                }
            }
            assertThat(fences).as("a grant for each request that reached a leader").isPositive();
            assertThat(client.epoch()).isEqualTo(lastEpoch);
            assertThat(client.fenceRecord()).isEqualTo(lastFence);
            assertThat(client.fenced()).isFalse();
            client.close();
        }
    }

    @Test
    @DisplayName("a process that sends no numbered request opens no epoch, and is not fenced by one that does")
    void aProcessThatOnlyReadsOpensNoEpochAndIsNeverFenced() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-readers"), 3,
                new SpikeVenue(2, 1 << 10).withMarketData(), "backoff", RESEND_MS, 1 << 12)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            long[] marketData = {0L};
            ClusterCommandClient reader = cluster.client(0, (request, outcome, command) -> { });
            try (ClusterSessionTransport idle = transport(cluster, 0);
                    MarketDataStreamReader feed = MarketDataStreamReader.connect(cluster.clientAeron(),
                            cluster.clientAeronDirectory(), cluster.ingressEndpoints(),
                            "aeron:udp?endpoint=127.0.0.1:0", cluster.outputChannel(),
                            ClusterProtocol.OUTPUT_STREAM_ID, new OutputStreamReader.MarketDataHandler() {
                                @Override
                                public void onMarketData(final long recordNumber, final long marketDataNumber,
                                        final DirectBuffer buffer, final int offset, final int length) {
                                    marketData[0]++;
                                }
                            })) {
                int[] events = {0};
                Runnable work = () -> {
                    reader.poll();
                    feed.poll(256);
                    while (idle.poll() != null) {
                        events[0]++;
                    }
                };
                // What the readers of a shard do: the market-data process asks for a book refresh by
                // itself; a replica asks for a replay; an operator's tool asks for a digest.
                SpikeCluster.await(() -> feed.refreshed() && reader.incarnation() != 0L, TIMEOUT, work,
                        "the market-data process's book refresh");
                assertThat(reader.requestReplay(1L, Long.MAX_VALUE)).isTrue();
                assertThat(reader.requestBookRefresh(55L)).isTrue();
                assertThat(reader.requestDigest()).isTrue();
                SpikeCluster.await(() -> service.digestCommandNumber() >= 3L
                        && idle.drainedThrough(service.eventNumber()), TIMEOUT, work,
                        "the incarnation and both refreshes, and the digest after them");

                UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
                long refreshes = 0;
                for (long number = 1; number <= service.eventNumber(); number++) {
                    service.outputRecord(number, record);
                    int kind = ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET));
                    assertThat(kind).as("record %d: the incarnation's, or a refresh's", number).isIn(
                            ClusterProtocol.OUT_INCARNATION, ClusterProtocol.OUT_MD, ClusterProtocol.OUT_REFRESHED);
                    refreshes += kind == ClusterProtocol.OUT_REFRESHED ? 1 : 0;
                }
                assertThat(service.commandNumber()).as("no command number but the incarnation's and each refresh's")
                        .isEqualTo(1 + refreshes);
                assertThat(reader.epoch()).as("no epoch was asked for").isZero();
                assertThat(reader.fenceRecord()).isZero();
                assertThat(idle.epoch()).isZero();

                // Another process of producer 0 that does send numbered requests opens an epoch.
                long before = marketData[0];
                List<Integer> outcomes = new ArrayList<>();
                ClusterCommandClient sender = cluster.client(0, (request, outcome, command) -> outcomes.add(outcome));
                assertThat(sender.send(order(1))).isEqualTo(1L);
                SpikeCluster.await(() -> sender.unacknowledged() == 0, TIMEOUT, () -> {
                    sender.poll();
                    work.run();
                }, "the sender's order");
                assertThat(outcomes).containsExactly(ClusterProtocol.APPLIED);
                assertThat(sender.epoch()).isPositive();
                assertThat(kindOf(service, sender.fenceRecord())).isEqualTo(ClusterProtocol.OUT_FENCE);

                // The readers pass its fence record by, and go on.
                SpikeCluster.await(() -> idle.drainedThrough(service.eventNumber())
                        && feed.lastRecordNumber() == service.eventNumber() && marketData[0] > before, TIMEOUT, work,
                        "the readers to read past the fence record, to the order's market data");
                assertThat(idle.fenced()).as("a process with no epoch is not fenced").isFalse();
                assertThat(idle.epoch()).isZero();
                assertThat(reader.fenced()).isFalse();
                assertThat(reader.epoch()).isZero();
                assertThat(events[0]).as("the order's report").isPositive();

                // A session's logon and logoff, an alive entry and a suspended order's end: each writes
                // a record, and the readers are given nothing for it.
                long marketDataBefore = marketData[0];
                int eventsBefore = events[0];
                long recordsBefore = service.eventNumber();
                assertThat(sender.sendSession(true, 2, "SENDER", 0L)).isEqualTo(2L);
                assertThat(sender.sendAlive()).isEqualTo(3L);
                assertThat(sender.sendSuspendedEnd(77L, ClusterProtocol.END_EXPIRED, "", 0L)).isEqualTo(4L);
                assertThat(sender.sendSession(false, 2, "SENDER", 0L)).isEqualTo(5L);
                SpikeCluster.await(() -> sender.unacknowledged() == 0 && idle.drainedThrough(service.eventNumber())
                        && feed.lastRecordNumber() == service.eventNumber(), TIMEOUT, () -> {
                            sender.poll();
                            work.run();
                        }, "the readers to read past the four records");
                assertThat(service.eventNumber()).as("one record each").isEqualTo(recordsBefore + 4);
                assertThat(marketData[0]).as("the market-data reader delivers nothing for them")
                        .isEqualTo(marketDataBefore);
                assertThat(events[0]).as("nor does a reader of the events").isEqualTo(eventsBefore);

                long commands = service.commandNumber();
                assertThat(reader.requestBookRefresh(56L)).isTrue();
                SpikeCluster.await(() -> service.commandNumber() == commands + 1, TIMEOUT, work,
                        "a reader's request served after the grant as before it");
                sender.close();
            } finally {
                reader.close();
            }
        }
    }

    @Test
    @DisplayName("a log whose incarnation changes under a gateway stops it, and another producer opens its epoch again")
    void aChangedIncarnationStopsAGatewayAndAnotherProducerOpensAgain() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-restored"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            List<ClusterCommandClient.Fenced> told = new ArrayList<>();
            List<ClusterCommandClient.Fenced> adminTold = new ArrayList<>();
            try (ClusterSessionTransport gateway = transport(cluster, PRODUCER);
                    ClusterSessionTransport admin = transport(cluster, PRODUCER + 1)) {
                gateway.stopAtRestore(); // it holds state made from the shard's output
                gateway.onFenced(told::add);
                admin.onFenced(adminTold::add);
                // Two clients that read no output: one that stops at a restore, and one that does not.
                List<ClusterCommandClient.Fenced> askingTold = new ArrayList<>();
                List<Integer> plainOutcomes = new ArrayList<>();
                ClusterCommandClient asking = cluster.client(PRODUCER + 2, (request, outcome, command) -> { });
                asking.stopAtRestore();
                asking.onFenced(askingTold::add);
                ClusterCommandClient plain = cluster.client(PRODUCER + 3, (request, outcome, command) ->
                        plainOutcomes.add(outcome));
                Runnable work = () -> {
                    drain(gateway);
                    drain(admin);
                    asking.poll();
                    plain.poll();
                };
                assertThat(gateway.send(order(1))).isTrue();
                assertThat(admin.send(order(2))).isTrue();
                asking.openEpoch();
                assertThat(plain.send(order(5))).isEqualTo(1L);
                SpikeCluster.await(() -> gateway.unacknowledged() == 0 && admin.unacknowledged() == 0
                        && asking.epoch() != 0 && plain.unacknowledged() == 0
                        && gateway.drainedThrough(service.eventNumber())
                        && admin.drainedThrough(service.eventNumber()), TIMEOUT, work, "the orders, and their output");
                int plainEpoch = plain.epoch();
                long first = service.incarnation();
                assertThat(asking.logIncarnation()).isEqualTo(first);
                int adminEpoch = admin.epoch();
                assertThat(adminEpoch).isPositive();

                // The log is forked under both, as after a restore that did not stop them first.
                List<Integer> forkOutcomes = new ArrayList<>();
                ClusterCommandClient operator = cluster.client(9, (request, outcome, command) -> { });
                long recordsBefore = service.eventNumber();
                long commandsBefore = service.commandNumber();
                long forked = ForkShardLogMain.fork(operator, 0L);
                assertThat(forked).isNotZero().isNotEqualTo(first);
                assertThat(operator.fenced()).as("the operator's own fork is no restore under it").isFalse();
                assertThat(operator.logIncarnation()).isEqualTo(forked);
                assertThat(operator.epoch()).as("the fork's sender opens no epoch").isZero();
                assertThat(operator.requestNumber()).as("and keeps no request").isZero();
                assertThat(service.eventNumber()).as("the fork wrote its record alone: no fence record")
                        .isEqualTo(recordsBefore + 1);
                assertThat(kindOf(service, recordsBefore + 1)).isEqualTo(ClusterProtocol.OUT_INCARNATION);
                assertThat(service.commandNumber()).isEqualTo(commandsBefore + 1);
                // The same fork sent again is applied once: the second is acknowledged a duplicate.
                operator.onAck((request, outcome, command) -> {
                    if (request == 0L) {
                        forkOutcomes.add(outcome);
                    }
                });
                SpikeCluster.await(() -> operator.sendFork(forked, 0L) == 0L, TIMEOUT, operator::poll,
                        "the fork taken");
                SpikeCluster.await(() -> !forkOutcomes.isEmpty(), TIMEOUT, operator::poll, "its acknowledgement");
                assertThat(forkOutcomes).containsExactly(ClusterProtocol.DUPLICATE);
                assertThat(service.incarnation()).isEqualTo(forked);
                assertThat(service.eventNumber()).as("nothing more was written").isEqualTo(recordsBefore + 1);
                assertThat(service.commandNumber()).as("and no command number taken").isEqualTo(commandsBefore + 1);
                operator.close();

                // Each reads a record of the new incarnation in the output.
                SpikeCluster.await(gateway::fenced, TIMEOUT, work, "the gateway to stop");
                assertThat(told).containsExactly(ClusterCommandClient.Fenced.LOG_RESTORED);
                assertThat(gateway.send(order(3))).as("it sends nothing more").isFalse();

                SpikeCluster.await(() -> admin.epoch() > adminEpoch, TIMEOUT, work, "the other producer's new epoch");
                assertThat(admin.fenced()).as("a producer that holds no state of the output goes on").isFalse();
                assertThat(adminTold).isEmpty();
                long commands = service.commandNumber();
                assertThat(admin.send(order(4))).isTrue();
                SpikeCluster.await(() -> admin.unacknowledged() == 0, TIMEOUT, work, "its order in the new epoch");
                assertThat(service.commandNumber()).as("applied").isEqualTo(commands + 1);
                assertThat(told).hasSize(1);

                // A client that reads no output learns it too, without asking: the leader tells every
                // connected client the new incarnation when the fork is applied.
                SpikeCluster.await(asking::fenced, TIMEOUT, work, "the client that stops at a restore");
                assertThat(asking.incarnation()).as("the shard's incarnation, as it was told").isEqualTo(forked);
                assertThat(askingTold).containsExactly(ClusterCommandClient.Fenced.LOG_RESTORED);
                assertThat(asking.send(order(6))).isEqualTo(ClusterCommandClient.FENCED);
                assertThat(asking.logIncarnation()).as("it keeps the incarnation that its state was made in")
                        .isEqualTo(first);
                SpikeCluster.await(() -> plain.epoch() > plainEpoch, TIMEOUT, work, "the other client's new epoch");
                assertThat(plain.logIncarnation()).isEqualTo(forked);
                assertThat(plain.incarnation()).isEqualTo(forked);
                assertThat(plain.fenced()).isFalse();
                assertThat(plain.send(order(7))).as("its requests go on from where they were").isEqualTo(2L);
                SpikeCluster.await(() -> plain.unacknowledged() == 0, TIMEOUT, work, "its order in the new epoch");
                assertThat(plainOutcomes).containsExactly(ClusterProtocol.APPLIED, ClusterProtocol.APPLIED);

                // A record of the incarnation that a client knows, or of none, is no restore.
                int reopened = plain.epoch();
                plain.incarnationSeen(forked);
                plain.incarnationSeen(0L);
                work.run();
                assertThat(plain.epoch()).isEqualTo(reopened);
                asking.close();
                plain.close();
            }
        }
    }

    @Test
    @DisplayName("a client that has an epoch is told its own fork's outcome: applied, a duplicate, refused")
    void aClientWithAnEpochIsToldItsOwnForksOutcome() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-own-fork"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            List<String> acks = new ArrayList<>();
            ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) ->
                    acks.add(request + ":" + outcome));
            assertThat(client.send(order(1))).isEqualTo(1L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "its order");
            int epoch = client.epoch();
            assertThat(epoch).isPositive();
            assertThat(acks).containsExactly("1:" + ClusterProtocol.APPLIED);
            acks.clear();
            long records = service.eventNumber();
            long first = service.incarnation();
            long forked = 0x5EED_0000_0000_0543L;

            // Applied: the acknowledgement is of request 0 and of no epoch, and reaches the listener.
            SpikeCluster.await(() -> client.sendFork(forked, client.restoreBoundary()) == 0L, TIMEOUT, client::poll,
                    "the fork taken");
            SpikeCluster.await(() -> !acks.isEmpty(), TIMEOUT, client::poll, "the fork's acknowledgement");
            assertThat(acks).containsExactly("0:" + ClusterProtocol.APPLIED);
            assertThat(service.incarnation()).isEqualTo(forked).isNotEqualTo(first);
            // The same fork again: a duplicate.
            SpikeCluster.await(() -> client.sendFork(forked, 0L) == 0L, TIMEOUT, client::poll, "the fork taken");
            SpikeCluster.await(() -> acks.size() == 2, TIMEOUT, client::poll, "the second acknowledgement");
            assertThat(acks.get(1)).isEqualTo("0:" + ClusterProtocol.DUPLICATE);
            // A fork to the parent's number: refused.
            SpikeCluster.await(() -> client.sendFork(first, 0L) == 0L, TIMEOUT, client::poll, "the fork taken");
            SpikeCluster.await(() -> acks.size() == 3, TIMEOUT, client::poll, "the third acknowledgement");
            assertThat(acks.get(2)).isEqualTo("0:" + ClusterProtocol.REFUSED);
            assertThat(service.incarnation()).isEqualTo(forked);

            // They moved no mark of the client, and its own fork is no restore under it.
            assertThat(client.acknowledgedThrough()).isEqualTo(1L);
            assertThat(client.requestNumber()).isEqualTo(1L);
            assertThat(client.fenced()).isFalse();
            assertThat(client.epoch()).as("it keeps its epoch").isEqualTo(epoch);
            assertThat(client.logIncarnation()).isEqualTo(forked);
            assertThat(service.eventNumber()).as("the applied fork's record alone").isEqualTo(records + 1);
            acks.clear();
            assertThat(client.send(order(2))).isEqualTo(2L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "its next order");
            assertThat(acks).containsExactly("2:" + ClusterProtocol.APPLIED);
            client.close();
        }
    }

    @Test
    @DisplayName("a client that holds an epoch, or has asked for one, asks for no other: one grant, one fence record")
    void aClientThatHoldsAnEpochAsksForNoOther() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-once"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            // A request for an epoch that is not answered is made again after 500 ms.
            long longerThanAnAsk = Duration.ofMillis(1_200).toNanos();

            // Asked twice while the first request is out: one request cycle, one grant.
            ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) -> { });
            SpikeCluster.await(() -> client.incarnation() != 0L, TIMEOUT, client::poll, "the shard's incarnation");
            client.openEpoch();
            client.poll();
            client.openEpoch();
            client.openEpoch();
            SpikeCluster.await(() -> client.epoch() != 0, TIMEOUT, client::poll, "its epoch");
            pollFor(longerThanAnAsk, client::poll);
            assertThat(fences(service, PRODUCER)).as("fence records of the producer").isEqualTo(1);
            int epoch = client.epoch();
            long fenceRecord = client.fenceRecord();

            // Asked again while it holds the epoch: nothing is asked.
            long commands = service.commandNumber();
            client.openEpoch();
            pollFor(longerThanAnAsk, client::poll);
            assertThat(client.epoch()).isEqualTo(epoch);
            assertThat(client.fenceRecord()).isEqualTo(fenceRecord);
            assertThat(fences(service, PRODUCER)).as("no second grant").isEqualTo(1);
            assertThat(service.commandNumber()).isEqualTo(commands);
            assertThat(client.send(order(1))).isEqualTo(1L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "its order, in that epoch");
            client.close();

            // A spare's takeover: its sessions are logged on, which opens the epoch by the first entry,
            // and then the fence is asked for. It is given the epoch that it holds, and no other.
            try (ClusterSessionTransport spare = transport(cluster, PRODUCER + 1)) {
                assertThat(spare.sendSession(true, 1, "SENDER-A", 0L)).isTrue();
                assertThat(spare.sendSession(true, 2, "SENDER-B", 0L)).isTrue();
                SpikeCluster.await(() -> spare.unacknowledged() == 0, TIMEOUT, () -> drain(spare), "the logons");
                int held = spare.epoch();
                long heldRecord = spare.fenceRecord();
                assertThat(held).isPositive();
                long records = service.eventNumber();

                assertThat(spare.openEpoch(TIMEOUT.toNanos())).as("the epoch that it holds").isEqualTo(held);
                pollFor(longerThanAnAsk, () -> drain(spare));
                assertThat(spare.epoch()).isEqualTo(held);
                assertThat(spare.fenceRecord()).isEqualTo(heldRecord);
                assertThat(fences(service, PRODUCER + 1)).as("its one fence record, before its logons").isEqualTo(1);
                assertThat(service.eventNumber()).as("no record was written for the second asking").isEqualTo(records);
                assertThat(spare.fenced()).isFalse();
            }
        }
    }

    @Test
    @DisplayName("a producer that opens again after a restore sends nothing twice, and a stale answer fences it not")
    void aProducerThatOpensAgainAfterARestoreSendsNothingTwice() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-reopen"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);
            List<String> acks = new ArrayList<>();
            List<ClusterCommandClient.Fenced> told = new ArrayList<>();
            ClusterCommandClient client = cluster.client(PRODUCER, (request, outcome, command) ->
                    acks.add(request + ":" + outcome));
            client.onFenced(told::add);
            assertThat(client.send(order(1))).isEqualTo(1L);
            assertThat(client.send(order(2))).isEqualTo(2L);
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "two orders");
            int oldEpoch = client.epoch();
            long commands = service.commandNumber();
            acks.clear();

            // Two more requests leave the client and are applied; the client does not read their
            // acknowledgements yet.
            assertThat(client.send(order(3))).isEqualTo(3L);
            assertThat(client.send(order(4))).isEqualTo(4L);
            client.poll();
            SpikeCluster.await(() -> service.commandNumber() == commands + 2, TIMEOUT, () -> { },
                    "both applied in the old epoch");
            assertThat(acks).isEmpty();

            // The log is forked, and the client learns of it first from the output (as its reader
            // would tell it), before it has read the two acknowledgements.
            ClusterCommandClient operator = cluster.client(9, (request, outcome, command) -> { });
            long forked = ForkShardLogMain.fork(operator, 0L);
            assertThat(forked).isNotZero();
            operator.close();
            client.incarnationSeen(forked);
            assertThat(client.epoch()).as("the old epoch is kept until the new one is given").isEqualTo(oldEpoch);
            assertThat(client.send(order(5))).as("kept, and not sent while the new epoch is asked for").isEqualTo(5L);
            assertThat(client.unacknowledged()).isEqualTo(3L);

            // A refusal for a stale epoch that arrives now (the restored log has not the old epoch)
            // does not fence it: it is asking for a new one. (Given to the client's egress directly.)
            UnsafeBuffer stale = new UnsafeBuffer(new byte[ClusterProtocol.ACK_LENGTH]);
            stale.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.ACK));
            stale.putInt(ClusterProtocol.PRODUCER_OFFSET, PRODUCER);
            stale.putInt(ClusterProtocol.EPOCH_OFFSET, oldEpoch);
            stale.putLong(ClusterProtocol.REQUEST_OFFSET, 5L);
            stale.putInt(ClusterProtocol.ACK_OUTCOME_OFFSET, ClusterProtocol.STALE_EPOCH);
            client.onEgress(stale, 0);
            assertThat(client.fenced()).isFalse();
            assertThat(told).isEmpty();
            assertThat(client.unacknowledged()).as("the request stays unacknowledged").isEqualTo(3L);
            assertThat(acks).isEmpty();

            // The acknowledgements of the old epoch still count, the new epoch is given, and the
            // request that was kept is sent in it, as its first.
            SpikeCluster.await(() -> client.unacknowledged() == 0, TIMEOUT, client::poll, "the new epoch, and order 5");
            assertThat(acks).as("each request acknowledged once, applied").containsExactly(
                    "3:" + ClusterProtocol.APPLIED, "4:" + ClusterProtocol.APPLIED, "5:" + ClusterProtocol.APPLIED);
            assertThat(client.epoch()).isGreaterThan(oldEpoch);
            assertThat(client.fenced()).isFalse();
            assertThat(client.resends()).as("nothing was sent again").isZero();
            assertThat(service.commandNumber()).as("orders 3 and 4 once each, the fork, the new grant, order 5")
                    .isEqualTo(commands + 5);
            assertThat(fences(service, PRODUCER)).as("the first grant, and the one after the restore").isEqualTo(2);
            // The output: orders 3 and 4 (commands + 1 and + 2) wrote one report each, and nothing
            // after the new grant but order 5's.
            UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
            List<Long> reportsOf = new ArrayList<>();
            for (long number = 1; number <= service.eventNumber(); number++) {
                service.outputRecord(number, record);
                long command = record.getLong(ClusterProtocol.OUT_COMMAND_OFFSET);
                if (ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)) == ClusterProtocol.OUT_EVENT
                        && command > commands) {
                    reportsOf.add(command);
                }
            }
            assertThat(reportsOf).as("the commands of the event records since order 2: orders 3, 4 and 5, once each")
                    .containsExactly(commands + 1, commands + 2, commands + 5);
            client.close();
        }
    }

    @Test
    @DisplayName("the grant announces the fence record: a reader that the record did not reach asks for it")
    void theGrantAnnouncesTheFenceRecordToTheReader() {
        try (SpikeCluster cluster = new SpikeCluster(SpikeCluster.workDir("epoch-fence-announced"), 3,
                new SpikeVenue(1, 1 << 10), "backoff", RESEND_MS, 1 << 10)) {
            int leader = cluster.awaitLeader(TIMEOUT);
            MatchingClusteredService service = cluster.service(leader);

            // A quiet shard, and a transport that sends nothing but its request for an epoch: the
            // output is drained through the fence record, and the reader knows of that record.
            try (ClusterSessionTransport gateway = transport(cluster, PRODUCER)) {
                gateway.openEpoch(TIMEOUT.toNanos());
                long fenceRecord = gateway.fenceRecord();
                assertThat(gateway.announced()).as("the grant told the reader of the fence record")
                        .isGreaterThanOrEqualTo(fenceRecord);
                SpikeCluster.await(() -> gateway.drainedThrough(fenceRecord), TIMEOUT, () -> drain(gateway),
                        "the output drained through the fence record");
                assertThat(gateway.requestNumber()).as("with no other request sent on the shard").isZero();
                assertThat(service.eventNumber()).as("the fence record is the shard's last").isEqualTo(fenceRecord);
            }

            // The leader's live offer of the fence record is lost: a client and a reader wired as the
            // transport wires them, and a grant whose fence record never reaches the reader. (The
            // grant is given to the client's egress directly: it names a record that is not there.)
            List<long[]> asked = new ArrayList<>();
            boolean[] forward = {true};
            ClusterCommandClient client = cluster.client(PRODUCER + 1, (request, outcome, command) -> { });
            try (OutputStreamReader reader = new OutputStreamReader(cluster.clientAeron(), cluster.outputChannel(),
                    SpikeCluster.OUTPUT_STREAM_ID, (number, command, event) -> { },
                    (from, to) -> {
                        asked.add(new long[] {from, to});
                        return !forward[0] || client.requestReplay(from, to);
                    })) {
                client.onRecords(reader::expect);
                long last = service.eventNumber();
                SpikeCluster.await(() -> client.incarnation() != 0L && reader.lastEventNumber() == last, TIMEOUT,
                        () -> {
                            client.poll();
                            reader.poll(16);
                        }, "the reader at the shard's last record");
                pollFor(Duration.ofMillis(50).toNanos(), () -> reader.poll(16));
                forward[0] = false; // from here on the test only notes what the reader asks for
                asked.clear();
                assertThat(reader.announced()).as("no acknowledgement has told it of any record").isZero();

                long lost = last + 1;
                client.openEpoch(); // pending: the request has not left, and its token is still 0
                UnsafeBuffer grant = new UnsafeBuffer(new byte[ClusterProtocol.GRANT_LENGTH]);
                grant.putInt(ClusterProtocol.KIND_OFFSET, ClusterProtocol.versioned(ClusterProtocol.EPOCH_GRANT));
                grant.putInt(ClusterProtocol.PRODUCER_OFFSET, PRODUCER + 1);
                grant.putInt(ClusterProtocol.EPOCH_OFFSET, 77);
                grant.putLong(ClusterProtocol.REQUEST_OFFSET, 0L);
                grant.putLong(ClusterProtocol.GRANT_RECORD_OFFSET, lost);
                grant.putLong(ClusterProtocol.GRANT_INCARNATION_OFFSET, service.incarnation());
                client.onEgress(grant, 0);
                assertThat(client.epoch()).isEqualTo(77);
                assertThat(client.fenceRecord()).isEqualTo(lost);

                assertThat(reader.announced()).as("the grant announces its fence record, as an acknowledgement "
                        + "announces its last record").isEqualTo(lost);
                // Nothing arrives on the quiet stream: the reader asks the leader for the record.
                SpikeCluster.await(() -> !asked.isEmpty(), Duration.ofSeconds(5), () -> reader.poll(16),
                        "the reader to ask for the fence record");
                assertThat(asked.get(0)).as("from the first record that it lacks, up to the fence record")
                        .containsExactly(lost, lost);
            }
            client.close();
        }
    }

    /// The fence records of a producer in a shard's output.
    private static int fences(final MatchingClusteredService service, final int producer) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        int fences = 0;
        for (long number = 1; number <= service.eventNumber(); number++) {
            service.outputRecord(number, record);
            if (ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET)) == ClusterProtocol.OUT_FENCE
                    && record.getInt(ClusterProtocol.OUT_BODY_OFFSET) == producer) {
                fences++;
            }
        }
        return fences;
    }

    private static void pollFor(final long nanos, final Runnable work) {
        long until = System.nanoTime() + nanos;
        while (System.nanoTime() < until) {
            work.run();
        }
    }

    private static int kindOf(final MatchingClusteredService service, final long recordNumber) {
        UnsafeBuffer record = new UnsafeBuffer(new byte[ClusterProtocol.MAX_RECORD_LENGTH]);
        service.outputRecord(recordNumber, record);
        return ClusterProtocol.kindOf(record.getInt(ClusterProtocol.OUT_KIND_OFFSET));
    }

    private static void drain(final ClusterSessionTransport transport) {
        while (transport.poll() != null) {
            Thread.onSpinWait();
        }
    }

    private static ClusterSessionTransport transport(final SpikeCluster cluster, final int producer) {
        return ClusterSessionTransport.connect(cluster.clientAeron(), cluster.clientAeronDirectory(),
                cluster.ingressEndpoints(), "aeron:udp?endpoint=127.0.0.1:0", cluster.outputChannel(),
                ClusterProtocol.OUTPUT_STREAM_ID, producer, Duration.ofMillis(RESEND_MS).toNanos());
    }

    private static MutableMatchingCommand order(final long orderId) {
        MutableMatchingCommand command = new MutableMatchingCommand();
        command.commandType(CommandType.NEW_ORDER.wireValue()).sessionId(1).instrumentId(1).orderId(orderId)
                .side(0).orderType(OrderType.LIMIT.wireValue()).price(1_000).quantity(10).accountId(1).firmId(1)
                .clOrdId("");
        return command;
    }
}
