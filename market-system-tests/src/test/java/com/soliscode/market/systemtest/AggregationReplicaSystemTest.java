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
import java.util.concurrent.locks.LockSupport;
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
import com.soliscode.market.api.ClientBlock;
import com.soliscode.market.api.PriceScale;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelReplaceRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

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
@Tag("system")
class AggregationReplicaSystemTest {

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration FIX_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration REPORT_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration RECORDS_TIMEOUT = Duration.ofSeconds(60);
    private static final char BUY = '1';
    private static final char SELL = '2';
    private static final char LIMIT = '2';
    private static final char STOP_LIMIT = '4';

    private static final List<String> VENUE_PROCESSES = Stream.concat(TopologyCSystemTest.VENUE_PROCESSES.stream(),
        Stream.of("host-2:aggregation-replica", "host-3:aggregation-replica")).toList();

    private final Path workDir = Path.of("/tmp/aggregation-replica-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private final List<ArtioFixTestClient> clients = new ArrayList<>();

    /// An order that the test expects to be open, as it was first sent.
    record Open(String clOrdId, String sentClOrdId, char side, String price, long quantity, String account,
            long open, long done, boolean replaced, boolean suspended) {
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
    @DisplayName("each replica holds exactly the open orders, as the gateways sent them and with their quantities")
    void eachReplicaHoldsExactlyTheOpenOrdersAsSent() throws Exception {
        MediaDriver driver = mediaDriver;
        assertThat(driver).isNotNull();
        int orderEntryPort = SharedPortAllocator.allocate();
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
        orchestrator = fixture;
        OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_TIMEOUT);

        ArtioFixTestClient one = client("TESTOE1", orderEntryPort, driver);
        ArtioFixTestClient two = client("TESTOE2", orderEntryPort, driver);
        Map<String, Open> open = new TreeMap<>();

        // A rests, and is hit twice by the other session: a resting order's fills.
        send(one, "A", order(BUY, "50", 100).account("ACC-A"), '0');
        open.put("A", new Open("A", "A", BUY, "50", 100, "ACC-A", 100, 0, false, false));
        send(two, "b1", order(SELL, "50", 30), 'F');
        send(two, "b2", order(SELL, "50", 30), 'F');
        // D rests and is replaced: a new ClOrdID, price and quantity. Its record stays the order as first sent.
        send(one, "D", order(BUY, "49", 50).account("ACC-D"), '0');
        one.send(ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId("D").clOrdId("D2").symbol("AAPL")
            .side(BUY).orderType(LIMIT).quantity(new BigDecimal("40")).price(new BigDecimal("48")).build());
        one.awaitExecReportWithType("D2", '5', REPORT_TIMEOUT);
        open.put("D2", new Open("D2", "D", BUY, "49", 50, "ACC-D", 40, 0, true, false));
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
        open.put("ICE", new Open("ICE", "ICE", SELL, "55", 30, "ACC-I", 15, 15, false, false));
        // M rests and its replace fills whole against A.
        send(one, "M", order(SELL, "58", 20), '0');
        one.send(ArtioOrderCancelReplaceRequestBuilder.create().origClOrdId("M").clOrdId("M2").symbol("AAPL")
            .side(SELL).orderType(LIMIT).quantity(new BigDecimal("20")).price(new BigDecimal("50")).build());
        one.awaitExecReportWithType("M2", 'F', REPORT_TIMEOUT);
        open.put("A", new Open("A", "A", BUY, "50", 100, "ACC-A", 20, 80, false, false));
        // The other session rests three orders and disconnects: cancel on disconnect, one cancel of all.
        send(two, "c1", order(SELL, "70", 5), '0');
        send(two, "c2", order(SELL, "71", 6), '0');
        send(two, "c3", order(SELL, "72", 7), '0');
        two.stop();
        clients.remove(two);
        // An order that enters suspended: it is never acknowledged (T-0496), and has a record.
        one.send(order(BUY, "45", 25).clOrdId("SUSP").execInst("S").account("ACC-S").build());
        open.put("SUSP", new Open("SUSP", "SUSP", BUY, "45", 25, "ACC-S", 25, 0, false, true));

        for (final String host : List.of("host-2", "host-3")) {
            assertRecords(workDir.resolve("transport").resolve("aggregation").resolve(host), open);
        }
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

    /// Waits until a replica's newest checkpoint holds exactly the expected orders.
    private static void assertRecords(final Path directory, final Map<String, Open> expected) {
        List<String> wanted = expected.values().stream().map(order -> describe(order, "TESTOE1")).toList();
        long deadline = System.nanoTime() + RECORDS_TIMEOUT.toNanos();
        List<String> held = List.of("(no checkpoint in " + directory + ")");
        while (System.nanoTime() < deadline) {
            held = held(directory, held);
            if (held.equals(wanted)) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(250).toNanos());
        }
        assertThat(held).as("the records in %s", directory).containsExactlyElementsOf(wanted);
    }

    private static List<String> held(final Path directory, final List<String> before) {
        try (Stream<Path> files = Files.list(directory)) {
            Path newest = files.filter(file -> file.toString().endsWith(".ckpt")).sorted().reduce((a, b) -> b)
                .orElse(null);
            if (newest == null) {
                return before;
            }
            Map<String, String> held = new TreeMap<>();
            for (final OrderRecord record : CheckpointFile.read(newest, 1).all()) {
                ClientBlock.Order block = ClientBlock.decode(record.block(), 0, record.block().length);
                held.put(record.clOrdId(), describe(new Open(record.clOrdId(), block.order().clOrdId(),
                    block.order().side() == 0 ? BUY : SELL,
                    BigDecimal.valueOf(block.order().price(), PriceScale.DECIMALS).stripTrailingZeros()
                        .toPlainString(), block.order().quantity(), String.valueOf(block.account()),
                    record.openQuantity(), record.doneQuantity(), record.replaced(), record.suspended()),
                    record.senderCompId()));
            }
            return List.copyOf(held.values());
        } catch (final IOException | AggregationException e) {
            return before; // the directory is not there yet, or the file was thinned away while it was read
        }
    }

    private static String describe(final Open order, final String sender) {
        return order.clOrdId() + " (sent as " + order.sentClOrdId() + "): " + (order.side() == BUY ? "buy " : "sell ")
            + order.quantity() + " at " + order.price() + " for " + order.account() + ", open " + order.open()
            + ", done " + order.done() + (order.replaced() ? ", replaced" : "")
            + (order.suspended() ? ", suspended" : "") + " from " + sender;
    }
}
