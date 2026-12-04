/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.aggregation.AggregationException;
import com.soliscode.market.aggregation.CheckpointFile;
import com.soliscode.market.aggregation.OrderRecord;
import com.soliscode.market.aggregation.OrderRecords;
import com.soliscode.market.aggregation.ReadBackClient;
import com.soliscode.market.aggregation.ReadBackProtocol;
import com.soliscode.market.aggregation.ReadBackState;
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0539 (ADR 055; acceptance box 1) — the aggregation cluster's order records against what the
/// gateways sent, over the FIX wire: an orchestrated Topology C venue with a matching cluster of
/// three members and two aggregation replicas, each a process of its own.
///
/// What must be open at the end, and with what quantities, is worked out here from the orders that
/// the test sends and from how they must match, never from the venue's reports: a wrong report
/// would make the same wrong list. A replica's newest checkpoint must then hold exactly those
/// orders, in both directions.
///
/// T-0543 (ADR 056, sections 2 and 3) — the same replicas hold what a gateway reads back: an
/// accepted replace's block, each session's state and report tail, the gateway's fence record and
/// highest count, and the used `ClOrdID`s. Each replica is also asked for them as a gateway will
/// ask (`ReadBackClient`), and a suspended order's end ends its record.
@Tag("system")
class AggregationReplicaSystemTest {

    /// The session gateway's producer id (the orchestrator gives the session process 1).
    static final int GATEWAY = 1;
    static final List<String> REPLICA_HOSTS = List.of("host-2", "host-3");
    static final List<String> VENUE_PROCESSES = Stream.concat(TopologyCSystemTest.VENUE_PROCESSES.stream(),
        Stream.of("host-2:aggregation-replica", "host-3:aggregation-replica")).toList();

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration FIX_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration REPORT_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration RECORDS_TIMEOUT = Duration.ofSeconds(60);
    private static final char BUY = '1';
    private static final char SELL = '2';
    private static final char LIMIT = '2';
    private static final char STOP_LIMIT = '4';
    private static final long ANSWER_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final String ONE = "TESTOE1";
    private static final String TWO = "TESTOE2";

    private final Path workDir = Path.of("/tmp/aggregation-replica-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private final List<ArtioFixTestClient> clients = new ArrayList<>();

    /// An order that the test expects to be open: its `ClOrdID` now and the one before its last
    /// accepted replace (empty if none), and the order as the block in force says it (T-0543: the
    /// last accepted replace's block, else the new order's).
    record Open(String clOrdId, String previousClOrdId, String blockClOrdId, char side, String price, long quantity,
            String account, long open, long done, boolean replaced, boolean suspended) {
    }

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        mediaDriver = OrchestratedVenue.launchDriver("aggregation-replica");
    }

    @AfterEach
    void teardown() {
        for (final ArtioFixTestClient client : clients) {
            try { client.stop(); } catch (final RuntimeException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        if (fixture != null) {
            OrchestratedVenue.stopAll(fixture, VENUE_PROCESSES);
            fixture.close();
        }
        MediaDriver driver = mediaDriver;
        if (driver != null) {
            driver.close();
        }
    }

    @Test
    @DisplayName("each replica holds exactly the open orders and what a gateway reads back, and answers a gateway")
    void eachReplicaHoldsExactlyTheOpenOrdersAsSent() throws Exception {
        MediaDriver driver = mediaDriver;
        assertThat(driver).isNotNull();
        int orderEntryPort = SharedPortAllocator.allocate();
        orchestrator = deploy(workDir, orderEntryPort, driver, fixture -> orchestrator = fixture);

        ArtioFixTestClient one = client(ONE, orderEntryPort, driver);
        ArtioFixTestClient two = client(TWO, orderEntryPort, driver);
        Map<String, Open> open = new TreeMap<>();
        // Every ClOrdID that a session used, and whether its order has closed (T-0543).
        Map<String, Boolean> used = new TreeMap<>();

        // A rests, and is hit twice by the other session: a resting order's fills.
        send(one, "A", order(BUY, "50", 100).account("ACC-A"), '0');
        open.put("A", new Open("A", "", "A", BUY, "50", 100, "ACC-A", 100, 0, false, false));
        send(two, "b1", order(SELL, "50", 30), 'F');
        send(two, "b2", order(SELL, "50", 30), 'F');
        // D rests and is replaced: a new ClOrdID, price and quantity. T-0543: the accepted replace's block
        // becomes the record's, so the record is the order after the replace, and D is its previous ClOrdID.
        send(one, "D", order(BUY, "49", 50).account("ACC-D"), '0');
        one.send(ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId("D").clOrdId("D2").symbol("AAPL")
            .side(BUY).orderType(LIMIT).quantity(new BigDecimal("40")).price(new BigDecimal("48")).build());
        one.awaitExecReportWithType("D2", '5', REPORT_TIMEOUT);
        open.put("D2", new Open("D2", "D", "D2", BUY, "48", 40, "ACC-D", 40, 0, true, false));
        // E rests and is cancelled. F is an IOC and G a FOK that find nothing.
        send(one, "E", order(SELL, "60", 10), '0');
        one.send(ArtioOrderCancelRequestBuilder.create().origClOrdId("E").clOrdId("E-C").symbol("AAPL").side(SELL)
            .build());
        one.awaitExecReportWithType("E-C", '4', REPORT_TIMEOUT);
        send(one, "F", order(BUY, "40", 20).timeInForce('3'), '4');
        send(one, "G", order(BUY, "50", 500).timeInForce('4'), '4');
        // ICE is an iceberg of 30 showing 10. STP is a stop-limit buy that a trade at 55 triggers: the
        // other session's buy of 10 trades at 55, and the triggered stop then takes 5 more of the iceberg.
        send(one, "ICE", order(SELL, "55", 30).maxFloor(10).account("ACC-I"), '0');
        send(two, "STP", ArtioNewOrderSingleBuilder.create().symbol("AAPL").side(BUY).orderType(STOP_LIMIT)
            .quantity("5").price("56").stopPx(new BigDecimal("55")), '0');
        send(two, "h1", order(BUY, "55", 10), 'F');
        two.awaitExecReportWithType("STP", 'F', REPORT_TIMEOUT);
        open.put("ICE", new Open("ICE", "", "ICE", SELL, "55", 30, "ACC-I", 15, 15, false, false));
        // M rests and its replace fills whole against A: no record of it remains, and the last two reports
        // of this session are that trade's (the replace's fill, then A's).
        send(one, "M", order(SELL, "58", 20), '0');
        one.send(ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId("M").clOrdId("M2").symbol("AAPL")
            .side(SELL).orderType(LIMIT).quantity(new BigDecimal("20")).price(new BigDecimal("50")).build());
        one.awaitExecReportWithType("M2", 'F', REPORT_TIMEOUT);
        open.put("A", new Open("A", "", "A", BUY, "50", 100, "ACC-A", 20, 80, false, false));
        // The other session rests three orders and disconnects: cancel on disconnect, one cancel of all.
        send(two, "c1", order(SELL, "70", 5), '0');
        send(two, "c2", order(SELL, "71", 6), '0');
        send(two, "c3", order(SELL, "72", 7), '0');
        two.stop();
        clients.remove(two);
        // An order that enters suspended: it is never acknowledged (T-0496), and has a record.
        one.send(order(BUY, "45", 25).clOrdId("SUSP").execInst("S").account("ACC-S").build());
        open.put("SUSP", new Open("SUSP", "", "SUSP", BUY, "45", 25, "ACC-S", 25, 0, false, true));

        for (final String id : List.of("A", "D", "D2", "ICE", "SUSP")) {
            used.put(ONE + " " + id, false);
        }
        // The cancel's own ClOrdID (E-C) is a used one too, of an order that has closed.
        for (final String id : List.of("E", "E-C", "F", "G", "M", "M2")) {
            used.put(ONE + " " + id, true);
        }
        for (final String id : List.of("b1", "b2", "STP", "h1", "c1", "c2", "c3")) {
            used.put(TWO + " " + id, true);
        }
        List<String> wanted = wanted(open, used);
        try (Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()))) {
            for (int replica = 0; replica < REPLICA_HOSTS.size(); replica++) {
                OrderRecords state = awaitState(replicaDirectory(workDir, REPLICA_HOSTS.get(replica)), wanted);
                assertReadBack(state);
                assertAnswers(aeron, replica, state, open, used);
            }
        }

        // T-0543: the suspended order's cancel is its end. No report comes (T-0496), its record ends, and
        // its ClOrdID and the cancel's own (the end entry carries it) are then a closed order's.
        one.clearCaptured();
        one.send(ArtioOrderCancelRequestBuilder.create().origClOrdId("SUSP").clOrdId("SUSP-C").symbol("AAPL").side(BUY)
            .build());
        open.remove("SUSP");
        used.put(ONE + " SUSP", true);
        used.put(ONE + " SUSP-C", true);
        List<String> afterTheEnd = wanted(open, used);
        for (final String host : REPLICA_HOSTS) {
            awaitState(replicaDirectory(workDir, host), afterTheEnd);
        }
        assertThat(one.capturedMessages().stream().filter(message -> "8".equals(message.msgType())
                || "9".equals(message.msgType())).map(Object::toString).toList())
            .as("reports of the suspended order's cancel (T-0496: none)").isEmpty();
    }

    /// What a checkpoint holds for a gateway to read back, beyond the lists that [#awaitState] compared.
    private static void assertReadBack(final OrderRecords state) {
        ReadBackState readBack = state.readBack();
        ReadBackState.Producer gateway = readBack.producerOf(0, GATEWAY);
        assertThat(gateway).as("the gateway's producer in shard 0").isNotNull();
        assertThat(gateway.fenceRecord()).as("the gateway's fence record").isPositive();
        assertThat(gateway.fenceEpoch()).as("the gateway's epoch").isPositive();
        assertThat(gateway.fenceIncarnation()).as("the fence record's incarnation").isNotZero();
        assertThat(gateway.highestCount()).as("the gateway's highest count").isPositive();

        ReadBackState.Session one = readBack.session(0, ONE);
        assertThat(one).as("%s's session in shard 0", ONE).isNotNull();
        assertThat(one.loggedOn()).as("%s is logged on", ONE).isTrue();
        assertThat(one.producerId()).as("%s's gateway", ONE).isEqualTo(GATEWAY);
        assertThat(one.producerEpoch()).as("the epoch of %s's logon", ONE).isEqualTo(gateway.fenceEpoch());
        assertThat(one.sinceRecord()).as("the record of %s's logon", ONE).isGreaterThan(gateway.fenceRecord());
        // The session's last two reports are of the trade that M's replace made: the engine emits the
        // aggressor's fill and then the resting order's (ClobMatchingEngine). M2's is the order after the
        // replace, with the replace's block.
        List<ReadBackState.Report> tail = one.tail();
        assertThat(tail).as("%s's tail", ONE).hasSizeGreaterThanOrEqualTo(2);
        assertLastOfOne(tail.get(tail.size() - 1).after());
        ReadBackState.After replaced = tail.get(tail.size() - 2).after();
        assertThat(replaced.clOrdId()).isEqualTo("M2");
        assertThat(replaced.previousClOrdId()).isEqualTo("M");
        assertThat(replaced.openQuantity()).isZero();
        assertThat(replaced.doneQuantity()).isEqualTo(20);
        assertThat(replaced.fillValue()).isEqualTo(value("50", 20));
        ClientBlock.Order block = ClientBlock.decode(replaced.block(), 0, replaced.block().length);
        assertThat(block.type()).as("the block of M2's report").isEqualTo(ClientBlock.TYPE_REPLACE);
        assertThat(block.order().clOrdId()).isEqualTo("M2");
        assertThat(block.order().price()).isEqualTo(value("50", 1));
        assertThat(block.order().quantity()).isEqualTo(20);

        ReadBackState.Session two = readBack.session(0, TWO);
        assertThat(two).as("%s's session in shard 0", TWO).isNotNull();
        assertThat(two.loggedOn()).as("%s is logged on", TWO).isFalse();
        assertThat(two.sinceRecord()).as("the record of %s's logoff", TWO).isGreaterThan(one.sinceRecord());
        // The cancel on disconnect follows the logoff: its three reports end the session's tail.
        List<ReadBackState.Report> cancelled = two.tail().subList(Math.max(0, two.tail().size() - 3),
            two.tail().size());
        assertThat(cancelled.stream().map(report -> report.after().clOrdId()).toList())
            .as("the last three reports of %s's tail", TWO).containsExactlyInAnyOrder("c1", "c2", "c3");
        long loggedOff = two.sinceRecord();
        assertThat(cancelled).as("the reports of the cancel on disconnect follow the logoff")
            .allMatch(report -> report.recordNumber() > loggedOff);
    }

    private static void assertLastOfOne(final ReadBackState.After last) {
        assertThat(last.clOrdId()).as("the order of %s's last report", ONE).isEqualTo("A");
        assertThat(last.previousClOrdId()).isEmpty();
        assertThat(last.openQuantity()).isEqualTo(20);
        assertThat(last.doneQuantity()).isEqualTo(80);
        assertThat(last.fillValue()).as("the value of A's fills: 30, 30 and 20 at 50").isEqualTo(value("50", 80));
    }

    /// Asks a replica as a gateway will (ADR 056, section 4, step 3): its heading, the state as of the
    /// gateway's fence, and a session's tail as of the replica's own places.
    private static void assertAnswers(final Aeron aeron, final int replica, final OrderRecords state,
            final Map<String, Open> open, final Map<String, Boolean> used) {
        ReadBackState.Producer gateway = state.readBack().producerOf(0, GATEWAY);
        assertThat(gateway).isNotNull();
        try (ReadBackClient client = new ReadBackClient(aeron, gatewayEndpoint(replica), "127.0.0.1")) {
            ReadBackProtocol.Answer<ReadBackProtocol.Heading> heading = client.heading(ANSWER_NANOS);
            assertThat(heading.status()).as("replica %s's heading", replica).isEqualTo(ReadBackProtocol.Status.OK);
            ReadBackProtocol.Heading places = heading.value();
            assertThat(places).isNotNull();
            assertThat(places.ready()).as("replica %s is ready", replica).isTrue();
            assertThat(places.incomplete()).as("replica %s is incomplete", replica).isFalse();
            assertThat(places.places()).hasSize(1);
            assertThat(places.places().get(0).recordNumber()).isGreaterThan(gateway.fenceRecord());

            ReadBackProtocol.RecordId fence = new ReadBackProtocol.RecordId(gateway.fenceIncarnation(),
                gateway.fenceRecord());
            ReadBackProtocol.Answer<ReadBackProtocol.State> answer = client.state(GATEWAY, List.of(fence),
                ANSWER_NANOS);
            assertThat(answer.status()).as("replica %s's state as of the gateway's fence", replica)
                .isEqualTo(ReadBackProtocol.Status.OK);
            ReadBackProtocol.State read = answer.value();
            assertThat(read).isNotNull();
            assertThat(read.highestCount()).isEqualTo(gateway.highestCount());
            Map<String, String> orders = new TreeMap<>();
            for (final ReadBackProtocol.Order order : read.orders()) {
                ReadBackState.After now = order.now();
                orders.put(now.clOrdId(), describe(now.clOrdId(), now.previousClOrdId(), now.block(),
                    now.openQuantity(), now.doneQuantity(), now.fillValue(), !now.previousClOrdId().isEmpty(),
                    order.suspended(), order.senderCompId()));
            }
            assertThat(orders.values()).as("the open orders that replica %s answers", replica)
                .containsExactlyElementsOf(open.values().stream().map(order -> describe(order, ONE)).toList());
            Map<String, Boolean> answered = new TreeMap<>();
            for (final ReadBackProtocol.UsedClOrdId id : read.used()) {
                answered.put(id.senderCompId() + " " + id.clOrdId(), id.closed());
            }
            assertThat(answered).as("the used ClOrdIDs that replica %s answers", replica).isEqualTo(used);

            ReadBackProtocol.Answer<ReadBackProtocol.State> elsewhere = client.state(GATEWAY,
                List.of(new ReadBackProtocol.RecordId(gateway.fenceIncarnation() + 1, gateway.fenceRecord())),
                ANSWER_NANOS);
            assertThat(elsewhere.status()).as("a fence of another incarnation, asked of replica %s", replica)
                .isEqualTo(ReadBackProtocol.Status.NOT_AT_FENCE);
            assertThat(elsewhere.value()).isNull();

            ReadBackProtocol.Answer<List<ReadBackProtocol.TailReport>> tail = client.tail(ONE, places.places(),
                ANSWER_NANOS);
            assertThat(tail.status()).as("%s's tail, asked of replica %s", ONE, replica)
                .isEqualTo(ReadBackProtocol.Status.OK);
            List<ReadBackProtocol.TailReport> reports = tail.value();
            assertThat(reports).as("%s's tail, asked of replica %s", ONE, replica).isNotNull().isNotEmpty();
            assertThat(reports.get(reports.size() - 1).shard()).isZero();
            assertLastOfOne(reports.get(reports.size() - 1).report().after());
        }
    }

    /// Deploys Topology C with a matching cluster of three members and two aggregation replicas, all on
    /// the test's media driver, and waits for the order-entry port.
    ///
    /// @param started is given the fixture as soon as it runs, so that the caller's teardown stops it
    ///        even if the deploy fails
    static OrchestratorProcessFixture deploy(final Path workDir, final int orderEntryPort, final MediaDriver driver,
            final Consumer<OrchestratorProcessFixture> started) throws Exception {
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, settings(orderEntryPort, driver.aeronDirectoryName()));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c-aggregation.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate())
            .agentHost("host-2", SharedPortAllocator.allocate())
            .agentHost("host-3", SharedPortAllocator.allocate())
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
        started.accept(fixture);
        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_TIMEOUT);
        return fixture;
    }

    /// A replica's directory, where its checkpoints are.
    static Path replicaDirectory(final Path workDir, final String host) {
        return workDir.resolve("transport").resolve("aggregation").resolve(host);
    }

    /// Where a replica answers the gateways: the third of its three ports, which the orchestrator gives
    /// from `aeronBasePort + 3500` by the replica's place among the replicas
    /// (`ManifestHostResolver.addAggregationArgs`).
    static String gatewayEndpoint(final int replica) {
        return "127.0.0.1:" + (OrchestratedVenue.aeronBasePort() + 3500 + 3 * replica + 2);
    }

    private static ArtioNewOrderSingleBuilder order(final char side, final String price, final int quantity) {
        return ArtioNewOrderSingleBuilder.create().symbol("AAPL").side(side).orderType(LIMIT)
            .quantity(String.valueOf(quantity)).price(price);
    }

    /// Sends an order and waits for a report of it with the given ExecType: the next order, of this
    /// session or the other, is then sent after this one has reached the book.
    private static void send(final ArtioFixTestClient client, final String clOrdId,
            final ArtioNewOrderSingleBuilder order, final char execType) {
        client.send(order.clOrdId(clOrdId).build());
        client.awaitExecReportWithType(clOrdId, execType, REPORT_TIMEOUT);
    }

    private ArtioFixTestClient client(final String compId, final int port, final MediaDriver driver) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", port, compId, "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        clients.add(client);
        client.libraryStreamIds(13, 14); // the session engine's library streams
        client.start();
        client.awaitLogon(FIX_TIMEOUT);
        return client;
    }

    /// The venue's settings: the orchestrated venue's, with the order features that the script uses,
    /// cancel on disconnect for the second session, and the replicas' media driver and a checkpoint
    /// each second.
    private static String settings(final int orderEntryPort, final String aeronDirectory) {
        String settings = OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), aeronDirectory);
        String second = "        - target-comp-id: TESTOE2\n          heartbeat-interval: 30\n"
            + "          cancel-on-disconnect: false";
        assertThat(settings).contains(second).contains("    order-types: [LIMIT]").contains("    exec-inst: []")
            .contains("    time-in-force: [DAY]").contains("  config: { source: YAML }");
        return settings
            .replace(second, second.replace("cancel-on-disconnect: false", "cancel-on-disconnect: true"))
            .replace("    order-types: [LIMIT]", "    order-types: [LIMIT, STOP, STOP_LIMIT, ICEBERG]")
            .replace("    time-in-force: [DAY]", "    time-in-force: [DAY, IOC, FOK]")
            .replace("    exec-inst: []", "    exec-inst: [SUSPEND]")
            .replace("  config: { source: YAML }", "  config: { source: YAML }\n  aggregation: { aeron-dir: "
                + aeronDirectory + ", checkpoint-interval: 1s }");
    }

    /// What a replica must hold, as lines: the open orders (all the first session's), the used
    /// `ClOrdID`s of each session with whether their order closed, and each session's state.
    private static List<String> wanted(final Map<String, Open> open, final Map<String, Boolean> used) {
        List<String> lines = new ArrayList<>();
        open.values().forEach(order -> lines.add(describe(order, ONE)));
        used.forEach((id, closed) -> lines.add(used(id, closed, GATEWAY)));
        lines.add(ONE + " is logged on by gateway " + GATEWAY);
        lines.add(TWO + " is logged off");
        return lines;
    }

    private static String used(final String senderAndId, final boolean closed, final int producer) {
        return "used: " + senderAndId + (closed ? ", closed" : ", open") + ", by gateway " + producer;
    }

    /// Waits until a replica's newest checkpoint holds exactly what is wanted, and gives that state.
    private static OrderRecords awaitState(final Path directory, final List<String> wanted) {
        return awaitState(directory, AggregationReplicaSystemTest::lines, wanted, RECORDS_TIMEOUT);
    }

    /// Waits until a view of a replica's newest checkpoint is what is wanted, and gives that state.
    static OrderRecords awaitState(final Path directory, final Function<OrderRecords, List<String>> view,
            final List<String> wanted, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        List<String> held = List.of("(no checkpoint in " + directory + ")");
        while (System.nanoTime() < deadline) {
            OrderRecords state = newest(directory);
            if (state != null) {
                held = view.apply(state);
                if (held.equals(wanted)) {
                    return state;
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(250).toNanos());
        }
        assertThat(held).as("what the newest checkpoint in %s holds", directory).containsExactlyElementsOf(wanted);
        throw new IllegalStateException("the state changed after the time allowed");
    }

    /// A replica's newest checkpoint, or `null` if it has none that can be read now.
    static @Nullable OrderRecords newest(final Path directory) {
        try (Stream<Path> files = Files.list(directory)) {
            Path newest = files.filter(file -> file.toString().endsWith(".ckpt")).sorted().reduce((a, b) -> b)
                .orElse(null);
            return newest == null ? null : CheckpointFile.read(newest, 1);
        } catch (final IOException | AggregationException e) {
            return null; // the directory is not there yet, or the file was thinned away while it was read
        }
    }

    private static List<String> lines(final OrderRecords state) {
        Map<String, String> held = new TreeMap<>();
        for (final OrderRecord record : state.all()) {
            held.put(record.clOrdId(), describe(record.clOrdId(), record.previousClOrdId(), record.block(),
                record.openQuantity(), record.doneQuantity(), record.fillValue(), record.replaced(),
                record.suspended(), record.senderCompId()));
        }
        List<String> lines = new ArrayList<>(held.values());
        Map<String, String> used = new TreeMap<>();
        state.readBack().used().forEach((key, value) -> used.put(key.senderCompId() + " " + key.clOrdId(),
            used(key.senderCompId() + " " + key.clOrdId(), value.closed(), value.producerId())));
        lines.addAll(used.values());
        state.readBack().sessions().forEach((key, session) -> lines.add(key.senderCompId() + (session.loggedOn()
            ? " is logged on by gateway " + session.producerId() : " is logged off")
            + (key.shard() == 0 ? "" : " in shard " + key.shard())));
        return lines;
    }

    /// A record as a line, from its block.
    private static String describe(final String clOrdId, final String previousClOrdId, final byte[] encoded,
            final long open, final long done, final long fillValue, final boolean replaced, final boolean suspended,
            final String sender) {
        ClientBlock.Order block = ClientBlock.decode(encoded, 0, encoded.length);
        String price = BigDecimal.valueOf(block.order().price(), PriceScale.DECIMALS).stripTrailingZeros()
            .toPlainString();
        return line(new Open(clOrdId, previousClOrdId, block.order().clOrdId(), block.order().side() == 0 ? BUY : SELL,
            price, block.order().quantity(), String.valueOf(block.account()), open, done, replaced, suspended),
            fillValue, sender);
    }

    /// An expected order as a line. Each of the script's open orders that has fills rested, so every one
    /// of its fills is at its own price: the value of its fills is its price times its done quantity.
    private static String describe(final Open order, final String sender) {
        return line(order, value(order.price(), order.done()), sender);
    }

    private static String line(final Open order, final long fillValue, final String sender) {
        return order.clOrdId() + (order.previousClOrdId().isEmpty() ? "" : " (was " + order.previousClOrdId() + ")")
            + ", block " + order.blockClOrdId() + ": " + (order.side() == BUY ? "buy " : "sell ")
            + order.quantity() + " at " + order.price() + " for " + order.account() + ", open " + order.open()
            + ", done " + order.done() + ", fills' value " + fillValue + (order.replaced() ? ", replaced" : "")
            + (order.suspended() ? ", suspended" : "") + " from " + sender;
    }

    /// A price times a quantity, in the price's scaled units.
    private static long value(final String price, final long quantity) {
        return new BigDecimal(price).movePointRight(PriceScale.DECIMALS).longValueExact() * quantity;
    }
}
