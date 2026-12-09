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
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0617 (ADR 067, sections 3 and 9): the readers of RFQ's output that are processes of their own, in an
/// orchestrated Topology C with RFQ's cluster (`rfq-member` on each host): a market-data process
/// (`market-data-primary`'s profile, a layer of one, FIX market data on) and two drop-copy partitions, one for the
/// requester's firm (1) and one for the dealer's (2). One RFQ trade between the two firms:
///
/// - **Market data** (section 3): a market-data client of the process receives the trade's print, marked
///   `MDMkt=RFQ` (275), printed by the process's own reader of RFQ's output. (The SBE line drops RFQ prints by
///   design: it has lines for the matching shards only; FIX market data prints them.)
/// - **Drop copy** (section 9): each firm's drop-copy session receives the trade once, one TradeCaptureReport,
///   report id `R` and the trade's number (`TrdMatchID`, 880), both sides with their OrderIDs, its own side with
///   its ClOrdID (the requester's QuoteRespID, the dealer's QuoteID): each side found by its CompID's firm.
@Tag("system")
class RfqOutputConsumersSystemTest {

    private static final List<String> PROCESSES = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member", "host-1:rfq-member",
        "host-1:market-data-0", "host-2:matching-member", "host-2:rfq-member", "host-2:drop-copy",
        "host-3:matching-member", "host-3:rfq-member", "host-3:aggregation-replica", "host-3:drop-copy");

    private static final Logger LOG = LoggerFactory.getLogger(RfqOutputConsumersSystemTest.class);
    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration BIND_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration REPORTS_TIMEOUT = Duration.ofSeconds(60);
    private static final String VENUE = "TESTMARKET";
    private static final String REQUESTER = RfqClusterSystemTest.REQUESTER;
    private static final String DEALER = RfqClusterSystemTest.DEALER;
    private static final String COPY_ONE = "RFQDC1";
    private static final String COPY_TWO = "RFQDC2";
    private static final String MD = "MD0";

    private final Path workDir = Path.of("/tmp/rfq-output-consumers-orchestrated");
    private final List<MediaDriver> drivers = new ArrayList<>();
    private final List<RawFixClient> clients = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;

    @AfterEach
    void teardown() {
        for (final RawFixClient client : clients) {
            try {
                client.close();
            } catch (final IOException ignored) {
                // best effort
            }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        List<Long> running = new ArrayList<>();
        try {
            if (fixture != null) {
                for (final String process : PROCESSES) {
                    try {
                        running.addAll(OrchestratedVenue.pids(fixture, List.of(process)).values());
                    } catch (final RuntimeException e) {
                        LOG.info("{}'s process id was not read at the teardown", process);
                    }
                }
                OrchestratedVenue.stopAll(fixture, PROCESSES);
                fixture.close();
            }
        } finally {
            running.forEach(OrchestratedVenue::kill);
            String mark = workDir.toString();
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline) {
                List<ProcessHandle> left = ProcessHandle.allProcesses()
                    .filter(p -> p.pid() != ProcessHandle.current().pid() && p.isAlive()
                        && p.info().commandLine().map(line -> line.contains(mark)).orElse(false))
                    .toList();
                if (left.isEmpty()) {
                    break;
                }
                left.forEach(ProcessHandle::destroyForcibly);
                LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            }
        }
        drivers.forEach(MediaDriver::close);
        drivers.clear();
        clients.clear();
        orchestrator = null;
    }

    @Test
    @DisplayName("an rfq trade reaches market data's clients and each firm's drop copy once from rfq's output")
    void anRfqTradeReachesMarketDataAndEachFirmsDropCopyFromRfqsOutput() throws Exception {
        int orderEntryPort = SharedPortAllocator.allocate();
        int processBasePort = MarketDataLayerSystemTest.freeBlock(1);
        int slotBasePort = MarketDataLayerSystemTest.freeBlock(1);
        int copyA = SharedPortAllocator.allocate();
        int copyB = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy(orderEntryPort, processBasePort, slotBasePort, copyA, copyB);

        // The market-data process holds slot 0; its client subscribes to AAPL's book and trades.
        await(() -> {
            Integer holder = MarketDataLayerSystemTest.holders(fixture).get(0);
            return holder != null && holder == 0;
        }, "slot 0 held by market-data process 0");
        OrchestratedVenue.awaitListening(processBasePort, BIND_TIMEOUT);
        RawFixClient md = logOn(MD, processBasePort);
        TopologyBRelayRfqPrintSystemTest.subscribe(md, "AAPL");

        // Each firm's drop-copy session, once its instance has read the shards and RFQ's output.
        OrchestratedVenue.awaitListening(copyA, BIND_TIMEOUT);
        OrchestratedVenue.awaitListening(copyB, BIND_TIMEOUT);
        RawFixClient copyOne = logOnDropCopy(COPY_ONE, copyA);
        RawFixClient copyTwo = logOnDropCopy(COPY_TWO, copyB);

        // The trade: the dealer (firm 2) offers 11 on the requester's (firm 1) RFQ, which takes it.
        RawFixClient dealer = logOn(DEALER, orderEntryPort);
        RawFixClient requester = logOn(REQUESTER, orderEntryPort);
        LockSupport.parkNanos(Duration.ofSeconds(1).toNanos()); // the dealer is invited once RFQ has its logon
        String quoteReqId = "QR-" + System.nanoTime();
        String shown = requester.requestQuote(dealer, quoteReqId, "11", "");
        String hitId = "HIT-" + System.nanoTime();
        requester.hit(hitId, shown);
        String requesterFill = requester.report(hitId, 'F');
        String dealerFill = dealer.await(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("F"), "the dealer's fill");
        String requesterOrderId = RawFixClient.value(requesterFill, 37);
        String dealerOrderId = RawFixClient.value(dealerFill, 37);

        // Market data: the print, from the process's reader of RFQ's output.
        String print = TopologyBRelayRfqPrintSystemTest.awaitRfqPrint(md, "AAPL");
        assertThat(RawFixClient.value(print, 275)).isEqualTo("RFQ");

        // Drop copy: each firm's session, the trade once, both sides' OrderIDs, its own side's ClOrdID.
        String one = awaitReport(copyOne, requesterOrderId);
        String two = awaitReport(copyTwo, requesterOrderId);
        for (final String report : List.of(one, two)) {
            assertThat(RawFixClient.value(report, 571)).as("TradeReportID R and the trade's number: %s", report)
                .isEqualTo("R" + RawFixClient.value(report, 880)).matches("R[0-9]+");
            assertThat(RawFixClient.value(report, 17)).isEqualTo(RawFixClient.value(report, 571));
            assertThat(RawFixClient.value(report, 828)).as("TrdType").isEqualTo("0");
            assertThat(report).contains("|552=2|", "|55=AAPL|", "|37=" + requesterOrderId + "|",
                "|37=" + dealerOrderId + "|");
        }
        assertThat(RawFixClient.value(two, 571)).as("one trade, one report id").isEqualTo(RawFixClient.value(one,
            571));
        assertThat(one).as("the requester's firm's copy names its QuoteRespID").contains("|11=" + hitId + "|");
        assertThat(two).as("the dealer's firm's copy names its QuoteID").contains("|11=D-" + quoteReqId + "|");
        LockSupport.parkNanos(Duration.ofSeconds(2).toNanos()); // a repeat's chance to show
        assertThat(reports(copyOne)).as("firm 1's copy, once").hasSize(1);
        assertThat(reports(copyTwo)).as("firm 2's copy, once").hasSize(1);
    }

    private OrchestratorProcessFixture deploy(final int orderEntryPort, final int processBasePort,
            final int slotBasePort, final int copyA, final int copyB) throws IOException, InterruptedException {
        OrchestratedVenue.cleanWorkDir(workDir);
        for (final String host : List.of("host-1", "host-2", "host-3")) {
            drivers.add(OrchestratedVenue.launchDriver("rfq-consumers-" + host));
        }
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, settings(orderEntryPort));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c-rfq-consumers.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .token("processBasePort", Integer.toString(processBasePort))
            .token("slotBasePort", Integer.toString(slotBasePort))
            .token("dropCopyPortA", String.valueOf(copyA))
            .token("dropCopyPortB", String.valueOf(copyB))
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(0)))
            .agentHost("host-2", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(1)))
            .agentHost("host-3", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(2)))
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
        orchestrator = fixture;
        try {
            OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
            OrchestratedVenue.awaitListening(orderEntryPort, BIND_TIMEOUT);
        } catch (final Exception | AssertionError e) {
            for (final String host : List.of("host-1", "host-2", "host-3")) {
                Path log = workDir.resolve("agent-" + host + ".log");
                if (Files.exists(log)) {
                    LOG.error("The deploy failed; {}'s warnings and errors:\n{}", host, String.join("\n",
                        Files.readAllLines(log).stream().filter(line -> line.contains(" WARN ")
                            || line.contains(" ERROR ") || line.contains("Caused by")).limit(25)
                            .map(line -> line.length() > 300 ? line.substring(0, 300) : line).toList()));
                }
            }
            throw e;
        }
        return fixture;
    }

    /// The venue's overlay: RFQ on (as [RfqClusterSystemTest]'s: the requester's firm 1 and the dealer's firm 2,
    /// AAPL traded on the book and by RFQ), firm 1's market-data session on slot 0 and each firm's drop-copy
    /// session.
    private static String settings(final int orderEntryPort) {
        String settings = RfqClusterSystemTest.overlay(
            OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), null));
        String dealerFirm = "    - name: \"RFQ Dealer Firm\"\n";
        String venueSessions = "  sessions:\n    acceptor-comp-id: ";
        assertThat(settings).contains(dealerFirm, venueSessions);
        return settings
            .replace(dealerFirm, "        - { target-comp-id: " + MD + ", heartbeat-interval: 30, "
                + "session-type: MARKET_DATA, market-data-slot: 0 }\n"
                + "        - { target-comp-id: " + COPY_ONE + ", heartbeat-interval: 30, "
                + "cancel-on-disconnect: false, session-type: DROP_COPY }\n"
                + dealerFirm)
            .replace(venueSessions, "        - { target-comp-id: " + COPY_TWO + ", heartbeat-interval: 30, "
                + "cancel-on-disconnect: false, session-type: DROP_COPY }\n" + venueSessions);
    }

    private RawFixClient logOn(final String compId, final int port) throws IOException {
        RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        clients.add(client);
        client.logon("141=Y|");
        return client;
    }

    /// Logs a drop-copy client on, again until its instance has read every shard and RFQ's output (it logs a
    /// Logon out until then).
    private RawFixClient logOnDropCopy(final String compId, final int port) throws IOException {
        long deadline = System.nanoTime() + BIND_TIMEOUT.toNanos();
        while (true) {
            String reply;
            RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
            try {
                client.send("A", "98=0|108=30|141=Y|");
                reply = client.await(m -> RawFixClient.type(m).equals("A") || RawFixClient.type(m).equals("5"),
                    "the drop-copy Logon's reply");
            } catch (final IOException | AssertionError e) {
                reply = "no reply: " + e.getMessage(); // the instance is still starting
            }
            if (RawFixClient.type(reply).equals("A")) {
                clients.add(client);
                return client;
            }
            client.close();
            assertThat(System.nanoTime()).as("%s's drop-copy instance still refuses: %s", compId, reply)
                .isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        }
    }

    /// The drop-copy reports received, each a TradeCaptureReport.
    private static List<String> reports(final RawFixClient client) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("AE")).toList();
    }

    /// The report naming the requester's OrderID.
    private static String awaitReport(final RawFixClient client, final String requesterOrderId) {
        long deadline = System.nanoTime() + REPORTS_TIMEOUT.toNanos();
        while (true) {
            for (final String m : reports(client)) {
                if (m.contains("|37=" + requesterOrderId + "|")) {
                    return m;
                }
            }
            assertThat(System.nanoTime()).as("the report of %s did not arrive; received %s", requesterOrderId,
                client.received()).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
    }

    private static void await(final BooleanSupplier condition, final String what) {
        long deadline = System.nanoTime() + DEPLOY_TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("timed out waiting for %s", what).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
    }
}
