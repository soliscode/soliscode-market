/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.cluster;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import org.agrona.CloseHelper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;

import io.aeron.Aeron;
import io.aeron.archive.client.AeronArchive;
import io.aeron.cluster.ClusterControl;
import io.aeron.cluster.ConsensusModule;
import io.aeron.cluster.service.Cluster;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static com.soliscode.market.cluster.RfqClusterFixtures.FIRM_DEALER;
import static com.soliscode.market.cluster.RfqClusterFixtures.FIRM_REQUESTER;
import static com.soliscode.market.cluster.RfqClusterFixtures.OFFER;
import static com.soliscode.market.cluster.RfqClusterFixtures.Rec;
import static com.soliscode.market.cluster.RfqClusterFixtures.hit;
import static com.soliscode.market.cluster.RfqClusterFixtures.logon;
import static com.soliscode.market.cluster.RfqClusterFixtures.pass;
import static com.soliscode.market.cluster.RfqClusterFixtures.quote;
import static com.soliscode.market.cluster.RfqClusterFixtures.request;
import static com.soliscode.market.cluster.RfqClusterFixtures.session;
import static org.assertj.core.api.Assertions.assertThat;

/// T-0614 (ADR 066, boxes 1, 2 and 4): RFQ's cluster of three members, each running the [RfqClusteredService],
/// in this JVM. The requester's gateway is producer 1, the dealer's producer 2, each a [ShardClient] of RFQ's
/// cluster; the RFQ events are read from a running member's output recording. A command is acknowledged only once
/// a majority has it; an open RFQ's window expires at its deadline on a new leader, and its quote then trades; a
/// member restarted from a snapshot taken with a timer pending applies that timer's expiry with the others; and
/// every member restarted, from the log alone and from a snapshot, keeps an open RFQ and its pending timer.
@Tag("cluster-spike")
class RfqClusterTest {

    private static final Logger LOG = LoggerFactory.getLogger(RfqClusterTest.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final long HEARTBEAT_TIMEOUT_MS = 2_000L;
    private static final int GATEWAY_1 = 1;
    private static final int GATEWAY_2 = 2;
    private static final int REQUESTER = session(GATEWAY_1, 1);
    private static final int DEALER = session(GATEWAY_2, 1);
    /// How long a request that a majority cannot have is watched, unacknowledged.
    private static final Duration NO_MAJORITY = Duration.ofSeconds(3);

    @Test
    @DisplayName("a request, a quote and a selection are acknowledged only once a majority has them")
    void commandsAreAcknowledgedOnlyByAMajority() {
        try (RfqCluster cluster = new RfqCluster("t0614-rfq-majority")) {
            int leader = cluster.awaitLeader();
            Gateways gateways = cluster.gateways();
            gateways.logons();
            int first = (leader + 1) % 3;
            int second = (leader + 2) % 3;

            cluster.stop(first);
            gateways.acked(gateways.requester, request(REQUESTER, false, 60_000L), "the request, one member stopped");

            cluster.stop(second);
            gateways.notAcked(gateways.dealer, quote(1L, DEALER, OFFER), "the quote, two members stopped");
            cluster.restart(first);
            gateways.awaitAcked("the quote, once a member is back");

            cluster.stop(first);
            gateways.notAcked(gateways.requester, hit(1L, REQUESTER, 1L), "the selection, two members stopped");
            cluster.restart(first);
            gateways.awaitAcked("the selection, once a member is back");
            cluster.restart(second);

            Follower after = cluster.follow(leader);
            Rec quoted = after.await(rec -> rec.type() == RfqEvent.QUOTE_STATUS, gateways.work, "the quote taken");
            assertThat(quoted.event().rfqId()).isEqualTo(1L);
            Rec check = after.await(rec -> rec.type() == RfqEvent.RISK_CHECK, gateways.work, "the risk check");
            gateways.acked(gateways.requester, pass(check.event().checkId()), "the risk answer");
            after.await(rec -> after.count(RfqEvent.TRADE_EXECUTED) == 2, gateways.work, "the trade");
            assertThat(after.count(RfqEvent.REQUEST_ACCEPTED)).as("each command applied once").isOne();
            assertThat(after.count(RfqEvent.RISK_CHECK)).isOne();
            cluster.awaitDigests(gateways, "the members");
        }
    }

    @Test
    @DisplayName("the leader lost with an open RFQ: its window expires at its deadline on the new leader, and the "
            + "acknowledged quote is then selected and traded")
    void theLeaderLostWithAnOpenRfq() {
        try (RfqCluster cluster = new RfqCluster("t0614-rfq-leader-loss")) {
            int leader = cluster.awaitLeader();
            Gateways gateways = cluster.gateways();
            gateways.logons();
            gateways.acked(gateways.requester, request(REQUESTER, true, 6_000L), "the request");
            gateways.acked(gateways.dealer, quote(1L, DEALER, OFFER), "the quote");
            int follower = (leader + 1) % 3;
            Follower reader = cluster.follow(follower);
            long deadline = reader.await(rec -> rec.type() == RfqEvent.REQUEST_ACCEPTED, gateways.work,
                    "the request accepted").event().expireTimeMs();
            assertThat(reader.count(RfqEvent.QUOTE_PRESENTED)).as("sealed until the window closes").isZero();

            cluster.stop(leader);
            int newLeader = cluster.awaitLeader();
            Rec presented = reader.await(rec -> rec.type() == RfqEvent.QUOTE_PRESENTED, gateways.work,
                    "the window's expiry on the new leader");
            long seenAt = System.currentTimeMillis();
            LOG.info("RFQ leader {} -> {}: the window of deadline {} expired, seen {} ms after it", leader, newLeader,
                    deadline, seenAt - deadline);
            assertThat(seenAt).as("not before its deadline").isGreaterThanOrEqualTo(deadline);
            assertThat(presented.event().rfqId()).isEqualTo(1L);

            gateways.acked(gateways.requester, hit(1L, REQUESTER, 1L), "the selection, on the new leader");
            Rec check = reader.await(rec -> rec.type() == RfqEvent.RISK_CHECK, gateways.work, "the risk check");
            gateways.acked(gateways.requester, pass(check.event().checkId()), "the risk answer");
            reader.await(rec -> reader.count(RfqEvent.TRADE_EXECUTED) == 2, gateways.work, "the trade");
            cluster.restart(leader);
            cluster.awaitDigests(gateways, "the members after the old leader's return");
        }
    }

    @Test
    @DisplayName("a member restarted from a snapshot taken with a timer pending applies that expiry with the others")
    void aMemberRestartedFromASnapshotAppliesItsPendingTimer() {
        try (RfqCluster cluster = new RfqCluster("t0614-rfq-snapshot-timer")) {
            int leader = cluster.awaitLeader();
            Gateways gateways = cluster.gateways();
            gateways.logons();
            gateways.acked(gateways.requester, request(REQUESTER, true, 10_000L), "the request");
            gateways.acked(gateways.dealer, quote(1L, DEALER, OFFER), "the quote");
            cluster.snapshot(leader, gateways);
            pending(cluster, gateways, 1L);

            int restarted = (leader + 1) % 3;
            cluster.stop(restarted);
            cluster.restart(restarted);
            cluster.awaitJoined(restarted, gateways);
            assertThat(cluster.service(restarted).commandNumber()).as("restored, the timer still pending")
                    .isEqualTo(cluster.service(leader).commandNumber());

            Follower reader = cluster.follow(restarted);
            reader.await(rec -> rec.type() == RfqEvent.QUOTE_PRESENTED, gateways.work, "the expiry");
            assertThat(reader.count(RfqEvent.QUOTE_PRESENTED)).as("applied once").isOne();
            cluster.awaitDigests(gateways, "the restarted member and the others");
        }
    }

    @Test
    @DisplayName("every member restarted, from the log alone and then from a snapshot, with an open RFQ and its "
            + "timer pending: the RFQ then trades")
    void everyMemberRestartedWithAnOpenRfq() {
        try (RfqCluster cluster = new RfqCluster("t0614-rfq-whole-restart")) {
            cluster.awaitLeader();
            Gateways gateways = cluster.gateways();
            gateways.logons();

            // From the log alone: no snapshot has been taken.
            gateways.acked(gateways.requester, request(REQUESTER, true, 12_000L), "the first request");
            gateways.acked(gateways.dealer, quote(1L, DEALER, OFFER), "its quote");
            pending(cluster, gateways, 1L);
            cluster.restartAll();
            tradeAfterExpiry(cluster, gateways, 1L, 1);

            // From a snapshot, taken with the second RFQ open and its window pending.
            gateways.acked(gateways.requester, request(REQUESTER, true, 12_000L), "the second request");
            gateways.acked(gateways.dealer, quote(2L, DEALER, OFFER), "its quote");
            cluster.snapshot(cluster.awaitLeader(), gateways);
            pending(cluster, gateways, 2L);
            cluster.restartAll();
            tradeAfterExpiry(cluster, gateways, 2L, 2);
            cluster.awaitDigests(gateways, "every member after the restarts");
        }
    }

    /// The RFQ is open, its quote taken and its window's timer not yet fired.
    private static void pending(final RfqCluster cluster, final Gateways gateways, final long rfqId) {
        Follower reader = cluster.follow(cluster.awaitLeader());
        reader.await(rec -> rec.type() == RfqEvent.QUOTE_STATUS && rec.event().rfqId() == rfqId, gateways.work,
                "RFQ " + rfqId + "'s quote taken");
        assertThat(reader.events.stream().filter(rec -> rec.type() == RfqEvent.QUOTE_PRESENTED
                && rec.event().rfqId() == rfqId)).as("RFQ " + rfqId + "'s window still open").isEmpty();
        reader.close();
    }

    /// The RFQ's window expires (its timer kept across the restart), and its quote is hit and traded.
    private static void tradeAfterExpiry(final RfqCluster cluster, final Gateways gateways, final long rfqId,
            final int ordinal) {
        int member = cluster.awaitLeader();
        Follower reader = cluster.follow(member);
        reader.await(rec -> rec.type() == RfqEvent.QUOTE_PRESENTED && rec.event().rfqId() == rfqId, gateways.work,
                "RFQ " + rfqId + "'s expiry after the restart");
        long quoteId = reader.last(rec -> rec.type() == RfqEvent.QUOTE_PRESENTED && rec.event().rfqId() == rfqId)
                .event().quoteId();
        gateways.acked(gateways.requester, hit(rfqId, REQUESTER, quoteId), "the selection of RFQ " + rfqId);
        Rec check = reader.await(rec -> rec.type() == RfqEvent.RISK_CHECK && rec.event().rfqId() == rfqId,
                gateways.work, "RFQ " + rfqId + "'s risk check");
        gateways.acked(gateways.requester, pass(check.event().checkId()), "the risk answer");
        reader.await(rec -> reader.count(RfqEvent.TRADE_EXECUTED) == 2 * ordinal, gateways.work,
                "RFQ " + rfqId + "'s trade");
        assertThat(reader.count(RfqEvent.QUOTE_PRESENTED)).as("each window expired once").isEqualTo(ordinal);
        reader.close();
    }

    /// The two gateways: their clients, and the work that polls them.
    private static final class Gateways implements AutoCloseable {
        final Runnable work;
        private final ShardClient<RfqCommand> requester;
        private final ShardClient<RfqCommand> dealer;

        Gateways(final ShardClient<RfqCommand> requesterArg, final ShardClient<RfqCommand> dealerArg) {
            this.requester = requesterArg;
            this.dealer = dealerArg;
            this.work = () -> {
                requester.poll();
                dealer.poll();
            };
        }

        void logons() {
            acked(dealer, logon(DEALER, "DLR-A", true, FIRM_DEALER), "the dealer's logon");
            acked(requester, logon(REQUESTER, "BUY-SIDE", false, FIRM_REQUESTER), "the requester's logon");
        }

        void acked(final ShardClient<RfqCommand> client, final RfqCommand command, final String what) {
            SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, work, "room for " + what);
            awaitAcked(what);
        }

        void awaitAcked(final String what) {
            SpikeCluster.await(() -> requester.unacknowledged() == 0 && dealer.unacknowledged() == 0, TIMEOUT, work,
                    what);
        }

        void notAcked(final ShardClient<RfqCommand> client, final RfqCommand command, final String what) {
            SpikeCluster.await(() -> client.send(command) > 0, TIMEOUT, work, "room for " + what);
            long until = System.nanoTime() + NO_MAJORITY.toNanos();
            while (System.nanoTime() < until) {
                work.run();
                assertThat(client.unacknowledged()).as(what + ": not acknowledged").isOne();
                SpikeCluster.pause(1);
            }
        }

        @Override
        public void close() {
            CloseHelper.quietCloseAll(requester, dealer);
        }
    }

    /// The RFQ events of a member's output recording, from its first record. A replay that the member's archive
    /// ends (a recording not yet extended after its member's restart) is opened again from the start.
    private static final class Follower implements AutoCloseable {
        private final AeronArchive archive;
        private final String replayChannel;
        private final int streamId;
        private final List<Rec> events = new ArrayList<>();
        private OutputRecordingReader reader;
        private boolean closed;

        Follower(final AeronArchive archiveArg, final String replayChannelArg, final int streamIdArg) {
            this.archive = archiveArg;
            this.replayChannel = replayChannelArg;
            this.streamId = streamIdArg;
            this.reader = open();
        }

        /// Opens a reader from the recording's start, again while the member has no recording yet.
        private OutputRecordingReader open() {
            events.clear();
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (true) {
                try {
                    return OutputRecordingReader.open(archive, replayChannel, streamId, null,
                            (place, buffer, offset, length) -> {
                                Rec rec = RfqClusterFixtures.rec(buffer, offset, length);
                                if (rec != null) {
                                    events.add(rec);
                                }
                            }, RfqProtocol.SHAPE);
                } catch (final OutputRecordingException e) {
                    if (e.reason() != OutputRecordingException.Reason.UNAVAILABLE || System.nanoTime() > deadline) {
                        throw e;
                    }
                    SpikeCluster.pause(50);
                }
            }
        }

        private void poll() {
            try {
                reader.poll();
            } catch (final OutputRecordingException e) {
                if (e.reason() != OutputRecordingException.Reason.UNAVAILABLE) {
                    throw e;
                }
                LOG.info("Reading the recording again: {}", e.getMessage());
                CloseHelper.quietClose(reader);
                SpikeCluster.pause(50);
                reader = open();
            }
        }

        /// Waits for an event, polling the gateways meanwhile.
        Rec await(final Predicate<Rec> wanted, final Runnable work, final String what) {
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (true) {
                Rec found = first(wanted);
                if (found != null) {
                    return found;
                }
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("timed out waiting for " + what + "; events "
                            + events.stream().map(Rec::type).toList());
                }
                work.run();
                poll();
            }
        }

        private @Nullable Rec first(final Predicate<Rec> wanted) {
            for (final Rec rec : events) {
                if (wanted.test(rec)) {
                    return rec;
                }
            }
            return null;
        }

        Rec last(final Predicate<Rec> wanted) {
            return events.stream().filter(wanted).reduce((a, b) -> b).orElseThrow();
        }

        int count(final int type) {
            return (int) events.stream().filter(rec -> rec.type() == type).count();
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                CloseHelper.quietCloseAll(reader, archive);
            }
        }
    }

    /// Three members of RFQ's cluster in this JVM, each with its own media driver, archive, consensus module and
    /// service, and a media driver of the test's clients and readers.
    private static final class RfqCluster implements AutoCloseable {
        private static final int MEMBERS = 3;
        private static final int READERS = 20;
        private final ShardMember.Spec[] specs = new ShardMember.Spec[MEMBERS];
        private final @Nullable RfqClusterMember[] members = new RfqClusterMember[MEMBERS];
        private final int basePort;
        private final int outputPort;
        private final MediaDriver clientDriver;
        private final Aeron clientAeron;
        /// The test's clients and readers, closed before the members and the clients' driver.
        private final List<AutoCloseable> opened = new ArrayList<>();
        private int readers;

        RfqCluster(final String name) {
            Path dir = SpikeCluster.workDir(name);
            this.basePort = SpikeCluster.freePortBlock(10 * MEMBERS + 10 + READERS);
            this.outputPort = basePort + 10 * MEMBERS + 1;
            List<String> hosts = List.of(SpikeCluster.host(), SpikeCluster.host(), SpikeCluster.host());
            for (int i = 0; i < MEMBERS; i++) {
                specs[i] = new ShardMember.Spec(i, hosts, basePort, dir.resolve("member-" + i).toFile(), true,
                        "backoff", HEARTBEAT_TIMEOUT_MS);
            }
            for (int i = 0; i < MEMBERS; i++) {
                launch(i, specs[i]);
            }
            this.clientDriver = MediaDriver.launch(new MediaDriver.Context()
                    .aeronDirectoryName(new File(dir.toFile(), "client-driver").getAbsolutePath())
                    .threadingMode(ThreadingMode.SHARED).dirDeleteOnStart(true).dirDeleteOnShutdown(true));
            this.clientAeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(clientDriver.aeronDirectoryName()));
        }

        private void launch(final int index, final ShardMember.Spec spec) {
            RfqClusteredService service = new RfqClusteredService(RfqClusterFixtures.engineFactory(timers -> { }),
                    "aeron:udp?endpoint=" + SpikeCluster.host() + ":" + outputPort, List.of(),
                    ClusterProtocol.OUTPUT_STREAM_ID, 1 << 10);
            members[index] = RfqClusterMember.launch(spec, service);
        }

        Gateways gateways() {
            Gateways gateways = new Gateways(client(GATEWAY_1), client(GATEWAY_2));
            opened.add(gateways);
            return gateways;
        }

        private ShardClient<RfqCommand> client(final int producer) {
            return ShardClient.connect(clientDriver.aeronDirectoryName(), specs[0].ingressEndpoints(),
                    "aeron:udp?endpoint=" + SpikeCluster.host() + ":0", 4290 + producer, new RfqCommandWriter(),
                    producer, 1 << 6, Duration.ofMillis(HEARTBEAT_TIMEOUT_MS).toNanos(),
                    (request, outcome, command) -> {
                        if (outcome != ClusterProtocol.APPLIED && outcome != ClusterProtocol.DUPLICATE) {
                            LOG.warn("Producer {}: request {} answered {}", producer, request, outcome);
                        }
                    });
        }

        /// A reader of a member's output recording.
        Follower follow(final int index) {
            int port = basePort + 10 * MEMBERS + 10 + readers++ % READERS;
            AeronArchive archive = AeronArchive.connect(new AeronArchive.Context()
                    .aeron(clientAeron)
                    .ownsAeronClient(false)
                    .controlRequestChannel("aeron:udp?endpoint=" + SpikeCluster.host() + ":"
                            + (basePort + 10 * index + 5))
                    .controlResponseChannel("aeron:udp?endpoint=" + SpikeCluster.host() + ":0"));
            Follower follower = new Follower(archive, "aeron:udp?endpoint=" + SpikeCluster.host() + ":" + port,
                    4500 + readers);
            opened.add(follower);
            return follower;
        }

        RfqClusteredService service(final int index) {
            RfqClusterMember member = members[index];
            if (member == null) {
                throw new IllegalStateException("member " + index + " is stopped");
            }
            return member.service();
        }

        List<Integer> running() {
            List<Integer> running = new ArrayList<>();
            for (int i = 0; i < MEMBERS; i++) {
                if (members[i] != null) {
                    running.add(i);
                }
            }
            return running;
        }

        int awaitLeader() {
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            while (System.nanoTime() < deadline) {
                for (final int i : running()) {
                    if (service(i).role() == Cluster.Role.LEADER) {
                        return i;
                    }
                }
                SpikeCluster.pause(10);
            }
            throw new IllegalStateException("no leader within " + TIMEOUT);
        }

        void awaitJoined(final int index, final Gateways gateways) {
            SpikeCluster.await(() -> {
                RfqClusterMember member = members[index];
                return member != null && member.isJoined();
            }, TIMEOUT, gateways.work, "member " + index + " joined");
        }

        void stop(final int index) {
            RfqClusterMember member = members[index];
            members[index] = null;
            CloseHelper.quietClose(member);
        }

        void restart(final int index) {
            launch(index, specs[index].restart());
        }

        /// Stops every member, then starts them all again with their logs and snapshots. The gateways are not
        /// polled meanwhile: a client reconnects, under the epoch it holds, once a leader is back.
        void restartAll() {
            for (int i = 0; i < MEMBERS; i++) {
                stop(i);
            }
            for (int i = 0; i < MEMBERS; i++) {
                restart(i);
            }
            awaitLeader();
        }

        /// The leader takes a snapshot, and so does every member.
        void snapshot(final int leader, final Gateways gateways) {
            List<Long> before = running().stream().map(i -> snapshots(i)).toList();
            ConsensusModule.Context context = consensus(leader);
            assertThat(ClusterControl.ToggleState.SNAPSHOT.toggle(context.controlToggleCounter())).isTrue();
            SpikeCluster.await(() -> {
                List<Integer> up = running();
                for (int i = 0; i < up.size(); i++) {
                    if (snapshots(up.get(i)) <= before.get(i)) {
                        return false;
                    }
                }
                return true;
            }, TIMEOUT, gateways.work, "the snapshot");
        }

        private long snapshots(final int index) {
            return consensus(index).snapshotCounter().get();
        }

        private ConsensusModule.Context consensus(final int index) {
            RfqClusterMember member = members[index];
            if (member == null) {
                throw new IllegalStateException("member " + index + " is stopped");
            }
            return member.consensusModule();
        }

        /// Every running member's state digest at the same command, and all equal.
        void awaitDigests(final Gateways gateways, final String what) {
            int leader = awaitLeader();
            SpikeCluster.await(() -> running().stream().allMatch(i -> {
                RfqClusterMember member = members[i];
                return member != null && member.isJoined()
                        && service(i).commandNumber() == service(leader).commandNumber();
            }), TIMEOUT, gateways.work, what + ": caught up");
            assertThat(gateways.requester.requestDigest()).isTrue();
            long commands = service(leader).commandNumber();
            SpikeCluster.await(() -> running().stream().allMatch(i -> service(i).digestCommandNumber() == commands),
                    TIMEOUT, gateways.work, what + ": the digests");
            assertThat(running().stream().map(i -> service(i).stateDigest()).distinct()).as(what + " agree")
                    .hasSize(1);
        }

        @Override
        public void close() {
            // A client left open ends the process when its driver closes: the clients and readers go first.
            for (int i = opened.size() - 1; i >= 0; i--) {
                CloseHelper.quietClose(opened.get(i));
            }
            CloseHelper.quietClose(clientAeron);
            for (int i = 0; i < MEMBERS; i++) {
                stop(i);
            }
            CloseHelper.quietClose(clientDriver);
        }
    }
}
