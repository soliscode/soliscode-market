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
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.locks.LockSupport;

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

/// T-0606 (ADR 064): drop copy as a role of its own on a matching cluster with two gateways, one partition of two
/// instances serving firm 1, fed from every shard's recorded output.
///
/// - A trade between a session of gateway 1 and one of gateway 2 reaches the drop-copy client once, with both
///   sides' `ClOrdID`s and a real `TransactTime` (ADR 057's refusal of drop copy with several gateways is gone).
/// - The instance the client is on is killed while trades are made, and started again by its agent: at the
///   client's next Logon it has every report, each `TradeReportID` once, the repeats `PossResend=Y` with the same
///   `TradeReportID` and `ExecID`. A trade made while it was away is among them.
/// - The client moves to the partition's other instance: the same reports, the same ids, marked.
/// - A TradeCaptureReportRequest from before the kept reports is refused, naming the earliest date kept.
@Tag("system")
class DropCopyRoleSystemTest {

    private static final List<String> PROCESSES = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member", "host-1:market-data-primary",
        "host-2:session-active", "host-2:matching-member", "host-2:market-data-standby",
        "host-2:aggregation-replica", "host-2:drop-copy", "host-3:matching-member", "host-3:aggregation-replica",
        "host-3:drop-copy");

    private static final Logger LOG = LoggerFactory.getLogger(DropCopyRoleSystemTest.class);
    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration BIND_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration REPORTS_TIMEOUT = Duration.ofSeconds(60);
    private static final String VENUE = "TESTMARKET";
    private static final String ONE = "TESTOE1";
    private static final String TWO = "TESTOE2";
    private static final String COPY = "TESTDC1";
    /// `market.drop-copy.resend-margin`, the default.
    private static final Duration RESEND_MARGIN = Duration.ofSeconds(1);

    private final Path workDir = Path.of("/tmp/drop-copy-orchestrated");
    private final List<MediaDriver> drivers = new ArrayList<>();
    private final List<RawFixClient> clients = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;

    @AfterEach
    void teardown() {
        for (final RawFixClient client : clients) {
            try { client.close(); } catch (final IOException ignored) { /* best effort */ }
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
    @DisplayName("drop copy from the output: two gateways, its instance killed and restarted, every report once")
    void dropCopyFromTheOutputSurvivesItsProcess() throws Exception {
        int portOne = SharedPortAllocator.allocate();
        int portTwo = SharedPortAllocator.allocate();
        int copyA = SharedPortAllocator.allocate();
        int copyB = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy(portOne, portTwo, copyA, copyB);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);
        OrchestratedVenue.awaitListening(copyA, BIND_TIMEOUT);

        RawFixClient one = logOn(ONE, portOne);
        RawFixClient two = logOn(TWO, portTwo);
        RawFixClient copy = logOnDropCopy(copyA);
        assertThat(RawFixClient.type(copy.await(m -> RawFixClient.type(m).equals("B"), "the News at Logon")))
            .isEqualTo("B");

        // Trade 1, between the two gateways' sessions: one report, both sides, a real time.
        trade(one, two, "S1", "B1");
        String first = awaitReport(copy, "S1");
        assertThat(first).contains("|11=S1|", "|11=B1|", "|552=2|");
        assertThat(RawFixClient.value(first, 60)).as("TransactTime is the fill's").startsWith("20");
        assertThat(RawFixClient.value(first, 571)).isEqualTo(RawFixClient.value(first, 17));

        // Trade 2, then the instance the client is on is killed; trade 3 while it is down.
        trade(one, two, "S2", "B2");
        awaitReport(copy, "S2");
        Long instanceA = OrchestratedVenue.pids(fixture, List.of("host-2:drop-copy")).get("host-2:drop-copy");
        assertThat(instanceA).isNotNull();
        OrchestratedVenue.kill(instanceA);
        OrchestratedVenue.awaitNotListening(copyA, BIND_TIMEOUT);
        clients.remove(copy);
        copy.close();
        trade(one, two, "S3", "B3");

        // Its agent starts it again: at the client's next Logon, every report of the day, marked, ids unchanged.
        OrchestratedVenue.awaitListening(copyA, BIND_TIMEOUT);
        Map<String, String> before = reportIds(List.of(first, report(copy, "S2")));
        RawFixClient again = logOnDropCopy(copyA);
        awaitReport(again, "S3");
        Map<String, String> afterRestart = reportIds(reports(again));
        assertThat(afterRestart.keySet()).as("every trade once by TradeReportID").containsExactlyInAnyOrder(
            "S1", "S2", "S3");
        assertThat(reports(again)).as("each trade once").hasSize(3)
            .allSatisfy(r -> assertThat(RawFixClient.value(r, 97)).as("a repeat, or made before the Logon: %s", r)
                .isEqualTo("Y"));
        assertThat(afterRestart).as("the same TradeReportID and ExecID as before the restart")
            .containsAllEntriesOf(before);

        // A trade made past the resend margin after the Logon (1 s: one made sooner may have been sent by the
        // instance before it was killed, and is marked) comes live, unmarked.
        LockSupport.parkNanos(RESEND_MARGIN.toNanos() * 2);
        trade(one, two, "S4", "B4");
        String live = awaitReport(again, "S4");
        assertThat(RawFixClient.value(live, 97)).as("a new report is not marked").isEmpty();

        // The partition's other instance: the same reports, the same ids, marked.
        OrchestratedVenue.awaitListening(copyB, BIND_TIMEOUT);
        RawFixClient other = logOnDropCopy(copyB);
        awaitReport(other, "S4");
        Map<String, String> onB = reportIds(reports(other));
        assertThat(onB).as("instance B's ids are instance A's").isEqualTo(reportIds(reports(again)));
        assertThat(reports(other)).as("every one made before the Logon to B, so marked").hasSize(4)
            .allSatisfy(r -> assertThat(RawFixClient.value(r, 97)).isEqualTo("Y"));

        // A request from before what is kept is refused, naming the earliest date kept.
        other.send("AD", "568=OLD|569=0|263=0|580=1|60=20000101-00:00:00|");
        String ack = other.await(m -> RawFixClient.type(m).equals("AQ"), "the request's answer");
        assertThat(RawFixClient.value(ack, 750)).as("rejected: %s", ack).isEqualTo("2");
        assertThat(RawFixClient.value(ack, 58)).contains("earliest trading date kept");
    }

    private OrchestratorProcessFixture deploy(final int portOne, final int portTwo, final int copyA,
            final int copyB) throws IOException, InterruptedException {
        OrchestratedVenue.cleanWorkDir(workDir);
        for (final String host : List.of("host-1", "host-2", "host-3")) {
            drivers.add(OrchestratedVenue.launchDriver("drop-copy-" + host));
        }
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, settings(portOne));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c-drop-copy.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .token("gatewayTwoPort", String.valueOf(portTwo))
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
            OrchestratedVenue.awaitListening(portOne, BIND_TIMEOUT);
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

    /// The venue's overlay: two gateways, and a drop-copy session of firm 1.
    private static String settings(final int orderEntryPort) {
        String settings = OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), null);
        assertThat(settings).contains("        - target-comp-id: TESTOE2\n");
        return settings.replace("        - target-comp-id: TESTOE2\n",
            "        - target-comp-id: " + COPY + "\n          heartbeat-interval: 30\n"
                + "          cancel-on-disconnect: false\n          session-type: DROP_COPY\n"
                + "        - target-comp-id: TESTOE2\n          gateway: 2\n");
    }

    private RawFixClient logOn(final String compId, final int port) throws IOException {
        RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        clients.add(client);
        client.logon("141=Y|");
        return client;
    }

    /// Logs the drop-copy client on, again until the instance has read every shard (it logs a Logon out until
    /// then).
    private RawFixClient logOnDropCopy(final int port) throws IOException {
        long deadline = System.nanoTime() + BIND_TIMEOUT.toNanos();
        while (true) {
            String reply;
            RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, COPY, VENUE, 1);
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
            assertThat(System.nanoTime()).as("the drop-copy instance still refuses: %s", reply).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        }
    }

    private static void trade(final RawFixClient seller, final RawFixClient buyer, final String sell,
            final String buy) throws IOException {
        seller.send("D", "11=" + sell + "|55=AAPL|54=2|60=" + RawFixClient.now() + "|38=1|40=2|44=60|59=0|");
        seller.report(sell, '0');
        buyer.send("D", "11=" + buy + "|55=AAPL|54=1|60=" + RawFixClient.now() + "|38=1|40=2|44=60|59=0|");
        buyer.report(buy, 'F');
        seller.report(sell, 'F');
    }

    /// The drop-copy reports received, each a TradeCaptureReport.
    private static List<String> reports(final RawFixClient client) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("AE")).toList();
    }

    /// The report of the trade whose seller's ClOrdID is `sell`, as received.
    private static String report(final RawFixClient client, final String sell) {
        return reports(client).stream().filter(m -> m.contains("|11=" + sell + "|")).findFirst().orElseThrow();
    }

    private static String awaitReport(final RawFixClient client, final String sell) {
        long deadline = System.nanoTime() + REPORTS_TIMEOUT.toNanos();
        while (true) {
            for (final String m : reports(client)) {
                if (m.contains("|11=" + sell + "|")) {
                    return m;
                }
            }
            assertThat(System.nanoTime()).as("the report of %s did not arrive; received %s", sell,
                client.received()).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(10).toNanos());
        }
    }

    /// Each trade's seller ClOrdID, with its `TradeReportID/ExecID`, failing if a trade is reported twice.
    private static Map<String, String> reportIds(final List<String> reports) {
        Map<String, String> ids = new TreeMap<>();
        Set<String> seen = new TreeSet<>();
        for (final String report : reports) {
            String id = RawFixClient.value(report, 571) + "/" + RawFixClient.value(report, 17);
            assertThat(seen.add(id)).as("TradeReportID %s once", id).isTrue();
            String sell = report.replaceAll("(?s).*\\|11=(S\\d+)\\|.*", "$1");
            ids.put(sell, id);
        }
        return ids;
    }
}
