/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OrderRecords;
import com.soliscode.market.aggregation.ReadBackState;
import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0543 (ADR 056, section 1) — a gateway that is fenced while it runs stops: an orchestrated
/// Topology C venue with a matching cluster of three members and two aggregation replicas, a FIX
/// client logged on and an order resting, and then a second process (this test) that opens an
/// epoch in the shard with the gateway's own producer id.
///
/// The FIX clients are connections of this test's own (`RawFixClient`), not libraries of the
/// gateway's FIX engine as the Artio test client is: what a participant sees of a gateway that
/// stops is its connection, and a library of the engine keeps its streams on the media driver,
/// which a gateway that starts again waits for.
///
/// The gateway's process was running and connected when it was fenced. It must learn it, say so,
/// disconnect its sessions and exit with status 71, and nothing that it sends after the fence may
/// be applied: the replicas hold the session as logged off since the second producer's fence
/// record, and no entry of the producer after it.
///
/// The orchestrator's agent counts the exit as a crash and starts the gateway again (the
/// supervisor reads the status in T-0513). The restarted gateway opens a newer epoch with its
/// first entry, a session's logon, and that fences this test's producer in its turn.
@Tag("system")
class FencedGatewaySystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(FencedGatewaySystemTest.class);
    private static final Duration EPOCH_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration FENCED_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration RESTART_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration RECORDS_TIMEOUT = Duration.ofSeconds(60);
    private static final String GATEWAY_PROCESS = "host-1:session-active";
    private static final String ONE = "TESTOE1";
    private static final String TWO = "TESTOE2";
    /// The stream of the leader's replies to this test's producer: none of the venue's.
    private static final int EGRESS_STREAM = 4399;
    /// The offset of shard 0's cluster ports from the Aeron base port (`ManifestHostResolver.clusterBasePort`).
    private static final int CLUSTER_PORT_OFFSET = 500;

    private final Path workDir = Path.of("/tmp/fenced-gateway-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private final List<RawFixClient> clients = new ArrayList<>();
    private @Nullable SecondProducer second;

    /// A second process of the gateway's producer: a cluster client with the same producer id, polled
    /// by a thread of its own, which is the only one that calls it.
    private static final class SecondProducer implements AutoCloseable {
        private final AtomicBoolean stop = new AtomicBoolean();
        private final AtomicBoolean alive = new AtomicBoolean();
        private final AtomicReference<@Nullable ClusterCommandClient> client = new AtomicReference<>();
        private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
        private final Thread thread;

        SecondProducer(final String aeronDirectory, final String ingressEndpoints) {
            thread = new Thread(() -> run(aeronDirectory, ingressEndpoints), "second-producer");
            thread.setDaemon(true);
            thread.start();
        }

        private void run(final String aeronDirectory, final String ingressEndpoints) {
            try (ClusterCommandClient connected = ClusterCommandClient.connect(aeronDirectory, ingressEndpoints,
                    "aeron:udp?endpoint=localhost:0", EGRESS_STREAM, AggregationReplicaSystemTest.GATEWAY, 16,
                    1_000_000_000L, (requestNumber, outcome, commandNumber) -> { })) {
                connected.openEpoch();
                client.set(connected);
                boolean sendsAlive = false;
                while (!stop.get()) {
                    if (!sendsAlive && alive.get()) {
                        connected.aliveEvery(Duration.ofMillis(200).toNanos());
                        sendsAlive = true;
                    }
                    if (connected.poll() == 0) {
                        LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
                    }
                }
            } catch (final RuntimeException e) {
                failure.set(e);
            }
        }

        /// From now on the producer sends an alive entry every 200 ms: a request, which the shard
        /// refuses once another process of the producer has a newer epoch.
        void sendAlive() {
            alive.set(true);
        }

        int epoch() {
            ClusterCommandClient connected = client.get();
            return connected == null ? 0 : connected.epoch();
        }

        long fenceRecord() {
            ClusterCommandClient connected = client.get();
            return connected == null ? 0L : connected.fenceRecord();
        }

        boolean fenced() {
            ClusterCommandClient connected = client.get();
            return connected != null && connected.fenced();
        }

        @Nullable Throwable failure() {
            return failure.get();
        }

        @Override
        public void close() {
            stop.set(true);
            try {
                thread.join(Duration.ofSeconds(10).toMillis());
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        mediaDriver = OrchestratedVenue.launchDriver("fenced-gateway");
    }

    @AfterEach
    void teardown() {
        SecondProducer producer = second;
        if (producer != null) {
            producer.close();
        }
        for (final RawFixClient client : clients) {
            try { client.close(); } catch (final IOException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            OrchestratedVenue.stopAll(fixture, AggregationReplicaSystemTest.VENUE_PROCESSES);
            fixture.close();
        }
        MediaDriver driver = mediaDriver;
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("a running gateway stops when another process of its producer opens an epoch, and what it sends "
        + "afterwards is not applied")
    void aRunningGatewayThatIsFencedStops() throws Exception {
        MediaDriver driver = mediaDriver;
        assertThat(driver).isNotNull();
        int orderEntryPort = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = AggregationReplicaSystemTest.deploy(workDir, orderEntryPort, driver,
            started -> orchestrator = started);

        // The gateway has an epoch in the shard, and a session with an order resting.
        RawFixClient one = logOn(ONE, orderEntryPort);
        one.send("D", "11=A|55=AAPL|54=1|60=" + RawFixClient.now() + "|38=100|40=2|44=50|59=0|");
        one.report("A", '0');
        Long oldPid = OrchestratedVenue.pids(fixture, List.of(GATEWAY_PROCESS)).get(GATEWAY_PROCESS);
        assertThat(oldPid).as("the gateway's process id").isNotNull();
        long gatewayPid = oldPid;
        assertThat(ProcessHandle.of(gatewayPid).map(ProcessHandle::isAlive).orElse(false))
            .as("the gateway's process %s runs", gatewayPid).isTrue();
        Path firstReplica = AggregationReplicaSystemTest.replicaDirectory(workDir, "host-2");
        OrderRecords before = AggregationReplicaSystemTest.awaitState(firstReplica, FencedGatewaySystemTest::lines,
            List.of("A open 100", ONE + " logged on"), RECORDS_TIMEOUT);
        ReadBackState.Producer gateway = before.readBack().producerOf(0, AggregationReplicaSystemTest.GATEWAY);
        assertThat(gateway).isNotNull();
        int gatewayEpoch = gateway.fenceEpoch();
        long gatewayFence = gateway.fenceRecord();
        assertThat(gatewayEpoch).as("the gateway's epoch").isPositive();
        Path gatewayLog = workDir.resolve("agent-host-1.log");
        assertThat(Files.readString(gatewayLog)).as("the gateway's log before the fence")
            .doesNotContain("This process is fenced");

        // A second process of producer 1 opens its epoch: the grant is the fence.
        String ingress = new ShardSource(List.of("127.0.0.1", "127.0.0.1", "127.0.0.1"),
            OrchestratedVenue.aeronBasePort() + CLUSTER_PORT_OFFSET).ingressEndpoints();
        SecondProducer producer = new SecondProducer(driver.aeronDirectoryName(), ingress);
        second = producer;
        await("the shard gives the second process of producer 1 an epoch", EPOCH_TIMEOUT, producer,
            () -> producer.epoch() != 0);
        int epoch = producer.epoch();
        long fence = producer.fenceRecord();
        LOG.info("The gateway had epoch {} (fence record {}); the second process has epoch {} (fence record {})",
            gatewayEpoch, gatewayFence, epoch, fence);
        assertThat(epoch).as("the second process's epoch").isGreaterThan(gatewayEpoch);
        assertThat(fence).as("the second process's fence record").isGreaterThan(gatewayFence);

        // The gateway learns it though it runs and is connected, says so, and stops with status 71.
        await("the gateway says that it is fenced", FENCED_TIMEOUT, producer,
            () -> read(gatewayLog).contains("This process is fenced"));
        assertThat(fencedLine(gatewayLog)).as("the gateway's line").contains("exit code 71");
        await("the gateway's process " + gatewayPid + " is gone", FENCED_TIMEOUT, producer,
            () -> !ProcessHandle.of(gatewayPid).map(ProcessHandle::isAlive).orElse(false));
        // The participant answers the venue's Logout with its own, as a FIX participant does.
        AtomicBoolean answered = new AtomicBoolean();
        await("the participant's connection is closed", FENCED_TIMEOUT, producer, () -> {
            if (!one.isClosed() && !answered.get()
                    && one.received().stream().anyMatch(message -> RawFixClient.type(message).equals("5"))) {
                answered.set(true);
                answerLogout(one);
            }
            return one.isClosed();
        });
        // The stop is an orderly one: the FIX engine and its library are closed in the ordinary way, so the
        // participant is logged out before its connection closes, and the watchdog has nothing to halt.
        List<String> received = one.received().stream().map(RawFixClient::type).toList();
        assertThat(received).as("the messages that the participant received, by type: a Logout is the last")
            .isNotEmpty().last().isEqualTo("5");
        String stopped = read(gatewayLog);
        assertThat(stopped).as("the fenced gateway's log")
            .doesNotContain("an Aeron client has terminated")
            .doesNotContain("Orderly shutdown did not finish within");

        // Nothing of the old gateway after the fence was applied: on each replica the session is logged off
        // since the second process's fence record, the producer's fence is that record, and no entry of the
        // producer follows it (the second process has sent none, and the restarted gateway has no session).
        for (final String host : AggregationReplicaSystemTest.REPLICA_HOSTS) {
            OrderRecords after = AggregationReplicaSystemTest.awaitState(
                AggregationReplicaSystemTest.replicaDirectory(workDir, host), FencedGatewaySystemTest::lines,
                List.of("A open 100", ONE + " logged off"), RECORDS_TIMEOUT);
            ReadBackState.Session session = after.readBack().session(0, ONE);
            assertThat(session).isNotNull();
            assertThat(session.sinceRecord()).as("%s is logged off since the fence record (%s)", ONE, host)
                .isEqualTo(fence);
            ReadBackState.Producer fenced = after.readBack().producerOf(0, AggregationReplicaSystemTest.GATEWAY);
            assertThat(fenced).isNotNull();
            assertThat(fenced.fenceEpoch()).as("producer 1's latest epoch (%s)", host).isEqualTo(epoch);
            assertThat(fenced.fenceRecord()).as("producer 1's latest fence record (%s)", host).isEqualTo(fence);
            assertThat(fenced.lastEntryTime()).as("the time of producer 1's last entry after the fence (%s)", host)
                .isZero();
        }
        assertThat(producer.fenced()).as("the second process is fenced before the gateway is back").isFalse();

        assertTheRestartedGatewayFencesTheSecondProcess(orderEntryPort, producer, epoch, gatewayPid);
    }

    /// The agent starts the gateway again. Its first entry, a session's logon, opens a newer epoch, and
    /// the shard then refuses the second process's next request: it is fenced in its turn.
    private void assertTheRestartedGatewayFencesTheSecondProcess(final int orderEntryPort,
            final SecondProducer producer, final int epoch, final long gatewayPid) throws IOException {
        OrchestratorProcessFixture fixture = orchestrator;
        assertThat(fixture).isNotNull();
        long deadline = System.nanoTime() + RESTART_TIMEOUT.toNanos();
        while (!OrchestratedVenue.listening(orderEntryPort) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(250).toNanos());
        }
        if (!OrchestratedVenue.listening(orderEntryPort)) {
            LOG.warn("The agent did not bring the gateway back within {}: the restart is not asserted",
                RESTART_TIMEOUT);
            return;
        }
        Long newPid = OrchestratedVenue.pids(fixture, List.of(GATEWAY_PROCESS)).get(GATEWAY_PROCESS);
        LOG.info("The agent started the gateway again: process {} (was {})", newPid, gatewayPid);
        assertThat(newPid).as("the restarted gateway's process id").isNotNull().isNotEqualTo(gatewayPid);
        producer.sendAlive();
        logOn(TWO, orderEntryPort);
        await("the second process is fenced by the restarted gateway's epoch", FENCED_TIMEOUT, producer,
            producer::fenced);
        for (final String host : AggregationReplicaSystemTest.REPLICA_HOSTS) {
            OrderRecords restarted = AggregationReplicaSystemTest.awaitState(
                AggregationReplicaSystemTest.replicaDirectory(workDir, host), FencedGatewaySystemTest::lines,
                List.of("A open 100", ONE + " logged off", TWO + " logged on"), RECORDS_TIMEOUT);
            ReadBackState.Producer latest = restarted.readBack().producerOf(0, AggregationReplicaSystemTest.GATEWAY);
            assertThat(latest).isNotNull();
            assertThat(latest.fenceEpoch()).as("the restarted gateway's epoch (%s)", host).isGreaterThan(epoch);
            ReadBackState.Session session = restarted.readBack().session(0, TWO);
            assertThat(session).isNotNull();
            assertThat(session.producerEpoch()).as("the epoch of %s's logon (%s)", TWO, host)
                .isEqualTo(latest.fenceEpoch());
        }
    }

    private RawFixClient logOn(final String compId, final int port) throws IOException {
        RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, "TESTMARKET", 1);
        clients.add(client);
        client.logon("141=Y|");
        return client;
    }

    /// The open orders with their open quantities, and each session of shard 0 with its state.
    private static List<String> lines(final OrderRecords state) {
        List<String> lines = new ArrayList<>();
        state.all().forEach(order -> lines.add(order.clOrdId() + " open " + order.openQuantity()));
        state.readBack().sessions().forEach((key, session) -> lines.add(key.senderCompId()
            + (session.loggedOn() ? " logged on" : " logged off")));
        return lines;
    }

    private static void await(final String what, final Duration timeout, final SecondProducer producer,
            final BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(producer.failure()).as("the second producer's failure").isNull();
            assertThat(System.nanoTime()).as("%s within %s", what, timeout).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
    }

    private static void answerLogout(final RawFixClient client) {
        try {
            client.send("5", "");
        } catch (final IOException e) {
            LOG.info("The Logout's answer was not sent: the connection had closed ({})", e.toString());
        }
    }

    private static String read(final Path file) {
        try {
            return Files.readString(file);
        } catch (final IOException e) {
            return "";
        }
    }

    private static String fencedLine(final Path log) {
        return read(log).lines().filter(line -> line.contains("This process is fenced")).findFirst().orElse("");
    }
}
