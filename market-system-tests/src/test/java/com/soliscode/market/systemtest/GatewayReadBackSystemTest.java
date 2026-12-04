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
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.OrderRecords;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0513 (ADR 056, sections 4 and 5) — a gateway keeps nothing that is not made from a shard's
/// log: after it is lost or restarted it reads its state back from an aggregation replica, its
/// sessions start again at 1, and the reports that a client may have missed are sent again.
/// Topology D, deployed by the orchestrator, three hosts simulated on this machine:
///
/// ```
///   host-1: session-active, admin-active, matching-member 0
///   host-2: session-cold-spare, matching-member 1, aggregation-replica
///   host-3: matching-member 2, market-data-primary, market-data-standby, aggregation-replica
/// ```
///
/// The gateway's processes are killed (`kill -9`), never stopped: it has no directory that
/// survives it (its FIX store is working files, and the orchestrated venue runs with persistence
/// off), so each of its starts is a start with nothing of its own.
///
/// **A restart on its own host** ([#aGatewayThatIsKilledAndRestartedServesItsOrdersAndSendsTheReportsAgain]):
/// the agent starts the gateway again. A Logon without `ResetSeqNumFlag=Y` is refused with a Logout
/// that says so, and the gateway asks the client for no resend. With the flag the session starts at
/// 1 and every report of the session arrives again with its `ExecID`, marked `PossResend=Y`, in
/// order. The open orders are served: a cancel, a replace and a fill, each with the order's
/// `ClOrdID`s, account and expiry as sent. A `ClOrdID` that is in the logs is refused as a
/// duplicate, an open order's and a closed one's; one that is in no log is a new order, once. A
/// suspended order is still suspended. A participant that was logged off when the gateway was
/// killed gets the reports made after its logoff. A later Logon to the same running gateway
/// continues its numbers and gets the reports since its logoff, unmarked.
///
/// **A takeover** ([#whenTheGatewaysHostIsLostTheSpareReadsTheStateBackAndServesTheOrders]): host-1
/// is lost (its agent and every process on it), the operator binds the session to host-2, and the
/// spare reads the state back, which fences the old gateway, and serves the same.
@Tag("system")
class GatewayReadBackSystemTest {

    static final List<String> VENUE_PROCESSES = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member",
        "host-2:session-cold-spare", "host-2:matching-member", "host-2:aggregation-replica",
        "host-3:matching-member", "host-3:market-data-primary", "host-3:market-data-standby",
        "host-3:aggregation-replica");

    private static final Logger LOG = LoggerFactory.getLogger(GatewayReadBackSystemTest.class);
    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration BIND_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration RECORDS_TIMEOUT = Duration.ofSeconds(60);
    private static final String GATEWAY = "host-1:session-active";
    private static final String VENUE = "TESTMARKET";
    private static final String ONE = "TESTOE1";
    private static final String TWO = "TESTOE2";

    private final Path workDir = Path.of("/tmp/gateway-read-back-orchestrated");
    private final List<MediaDriver> drivers = new ArrayList<>();
    private final List<RawFixClient> clients = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;
    private Map<String, Long> pids = Map.of();

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        for (final String host : List.of("host-1", "host-2", "host-3")) {
            drivers.add(OrchestratedVenue.launchDriver("gateway-read-back-" + host));
        }
    }

    @AfterEach
    void teardown() {
        for (final RawFixClient client : clients) {
            try { client.close(); } catch (final IOException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        // The processes as they are now too: an agent starts a killed process again under another id.
        List<Long> running = new ArrayList<>(pids.values());
        try {
            if (fixture != null) {
                for (final String process : VENUE_PROCESSES) {
                    try {
                        running.addAll(OrchestratedVenue.pids(fixture, List.of(process)).values());
                    } catch (final RuntimeException e) {
                        LOG.info("{}'s process id was not read at the teardown (its agent is gone)", process);
                    }
                }
                OrchestratedVenue.stopAll(fixture, VENUE_PROCESSES);
                fixture.close();
            }
        } finally {
            // Whatever the agents did: no process of this venue outlives the test and holds its ports.
            running.forEach(OrchestratedVenue::kill);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (System.nanoTime() < deadline && !ofThisVenue().isEmpty()) {
                ofThisVenue().forEach(ProcessHandle::destroyForcibly);
                LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            }
        }
        drivers.forEach(MediaDriver::close);
        // One instance serves both tests (the suite's lifecycle is per class): nothing is carried over.
        drivers.clear();
        clients.clear();
        orchestrator = null;
        pids = Map.of();
    }

    /// The processes that were started for this test's venue and still run: each has the work
    /// directory in its command line (its overlay, its transport root).
    private List<ProcessHandle> ofThisVenue() {
        String mark = workDir.toString();
        return ProcessHandle.allProcesses()
            .filter(process -> process.pid() != ProcessHandle.current().pid() && process.isAlive()
                && process.info().commandLine().map(line -> line.contains(mark)).orElse(false))
            .toList();
    }

    @Test
    @DisplayName("a gateway that is killed and restarted serves its orders and sends the reports again")
    void aGatewayThatIsKilledAndRestartedServesItsOrdersAndSendsTheReportsAgain() throws Exception {
        int port = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy(workDir, port, drivers);
        orchestrator = fixture;
        pids = OrchestratedVenue.pids(fixture, VENUE_PROCESSES);

        RawFixClient one = logOn(ONE, port);
        RawFixClient two = logOn(TWO, port);
        placeTheOrders(one, two);
        // TWO rests an order and logs off: its cancel on disconnect is reported after its logoff.
        newOrder(two, "r1", '2', 10, "70", "");
        two.report("r1", '0');
        two.logout();
        clients.remove(two);
        // Both replicas hold what the gateway will read back, the cancel of r1 included.
        List<String> wanted = List.of("A open 70", "D2 open 40", "G open 20", "SUSP open 25 suspended");
        for (final String host : List.of("host-2", "host-3")) {
            AggregationReplicaSystemTest.awaitState(AggregationReplicaSystemTest.replicaDirectory(workDir, host),
                GatewayReadBackSystemTest::openOrders, wanted, RECORDS_TIMEOUT);
        }
        List<String> before = engineReports(one);
        assertThat(before).as("the reports that %s had before the gateway was killed", ONE).hasSizeGreaterThan(6);

        long old = killTheGateway(fixture, port);
        OrchestratedVenue.awaitListening(port, BIND_TIMEOUT);
        Long restarted = OrchestratedVenue.pids(fixture, List.of(GATEWAY)).get(GATEWAY);
        assertThat(restarted).as("the restarted gateway's process").isNotNull().isNotEqualTo(old);
        assertThat(Files.readString(workDir.resolve("agent-host-1.log"))).as("the restarted gateway's read-back")
            .contains("Read-back: 4 open orders built (1 suspended, 2 good-till-date)");

        assertALogonWithoutAResetIsRefused(port);

        // With the reset the session starts at 1, and every report arrives again, marked, in order.
        RawFixClient again = logOn(ONE, port);
        for (final String execId : before) {
            again.await(m -> RawFixClient.type(m).equals("8") && RawFixClient.value(m, 17).equals(execId)
                && RawFixClient.value(m, 97).equals("Y"), "the report " + execId + " again, marked PossResend=Y");
        }
        again.settle();
        assertThat(engineReports(again)).as("the reports sent again, in the output's order").isEqualTo(before);
        assertThat(again.received().stream().filter(m -> RawFixClient.type(m).equals("2")).toList())
            .as("resend requests from the venue").isEmpty();

        assertTheLogsDecideWhatIsADuplicate(again);
        // The participant that was logged off when the gateway was killed gets what was made after
        // its logoff: the cancel on disconnect of the order that it had left resting.
        RawFixClient other = logOn(TWO, port);
        String waited = other.await(m -> RawFixClient.type(m).equals("8") && RawFixClient.value(m, 11).equals("r1")
            && RawFixClient.value(m, 150).equals("4"), "the cancel of r1, made after its participant's logoff");
        assertThat(RawFixClient.value(waited, 97)).as("the gateway before may have sent it: %s", waited)
            .isEqualTo("Y");
        assertTheOrdersAreServed(again, other);
        assertALaterLogonContinues(other, port);
    }

    @Test
    @DisplayName("when the gateway's host is lost the spare reads the state back and serves the orders")
    void whenTheGatewaysHostIsLostTheSpareReadsTheStateBackAndServesTheOrders() throws Exception {
        int port = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy(workDir, port, drivers);
        orchestrator = fixture;
        pids = OrchestratedVenue.pids(fixture, VENUE_PROCESSES);

        RawFixClient one = logOn(ONE, port);
        RawFixClient two = logOn(TWO, port);
        placeTheOrders(one, two);
        for (final String host : List.of("host-2", "host-3")) {
            AggregationReplicaSystemTest.awaitState(AggregationReplicaSystemTest.replicaDirectory(workDir, host),
                GatewayReadBackSystemTest::openOrders,
                List.of("A open 70", "D2 open 40", "G open 20", "SUSP open 25 suspended"), RECORDS_TIMEOUT);
        }
        List<String> before = engineReports(one);

        // The sessions are connected, and the host goes: a real crash, not a stop.
        loseHost1AndBindHost2(fixture, pids, port);
        assertThat(Files.readString(workDir.resolve("agent-host-2.log"))).as("the spare's read-back")
            .contains("Read-back: 4 open orders built (1 suspended, 2 good-till-date)");

        assertALogonWithoutAResetIsRefused(port);
        RawFixClient again = logOn(ONE, port);
        for (final String execId : before) {
            again.await(m -> RawFixClient.type(m).equals("8") && RawFixClient.value(m, 17).equals(execId)
                && RawFixClient.value(m, 97).equals("Y"), "the report " + execId + " again, marked PossResend=Y");
        }
        assertTheLogsDecideWhatIsADuplicate(again);
        assertTheOrdersAreServed(again, logOn(TWO, port));
    }

    /// ONE's orders: A rests and is partly filled by TWO; D is replaced (D2); E is cancelled; G is
    /// good till a date; SUSP enters suspended, and is good till a date too.
    private static void placeTheOrders(final RawFixClient one, final RawFixClient two) throws IOException {
        newOrder(one, "A", '1', 100, "50", "1=ACC-A|");
        one.report("A", '0');
        newOrder(two, "s1", '2', 30, "50", "");
        two.report("s1", 'F');
        one.report("A", 'F');
        newOrder(one, "D", '1', 50, "49", "1=ACC-D|");
        one.report("D", '0');
        one.send("G", "41=D|11=D2|55=AAPL|54=1|60=" + RawFixClient.now() + "|38=40|40=2|44=48|59=0|");
        one.report("D2", '5');
        newOrder(one, "E", '2', 10, "60", "");
        one.report("E", '0');
        one.send("F", "41=E|11=E-C|55=AAPL|54=2|60=" + RawFixClient.now() + "|");
        one.report("E-C", '4');
        one.send("D", "11=G|55=AAPL|54=1|60=" + RawFixClient.now() + "|38=20|40=2|44=47|59=6|432=20991231|");
        one.report("G", '0');
        one.send("D", "11=SUSP|55=AAPL|54=1|60=" + RawFixClient.now()
            + "|38=25|40=2|44=45|59=6|432=20991231|18=S|1=ACC-S|");
        one.settle();
    }

    /// A first Logon to a gateway that has started since, at another number than 1 and without the
    /// reset: a Logout that says what to do, and no resend request.
    private void assertALogonWithoutAResetIsRefused(final int port) throws IOException {
        RawFixClient continuing = new RawFixClient(port, RawFixClient.FIX44, ONE, VENUE, 40);
        clients.add(continuing);
        continuing.send("A", "98=0|108=30|");
        String reply = continuing.await(m -> RawFixClient.type(m).equals("A") || RawFixClient.type(m).equals("5"),
            "the answer to a Logon without a reset");
        assertThat(RawFixClient.type(reply)).as("a Logon without a reset is refused: %s", reply).isEqualTo("5");
        assertThat(RawFixClient.value(reply, 58)).as("the Logout's text").contains("ResetSeqNumFlag(141)=Y");
        assertThat(continuing.received().stream().map(RawFixClient::type).toList())
            .as("the venue asks the client to send nothing again").doesNotContain("2");
        continuing.close();
        clients.remove(continuing);
    }

    /// The orders that were read back are served: a cancel and a replace by the `ClOrdID`s as the
    /// client knows them, with the account and the expiry as sent, and a fill with the order's
    /// quantities. The suspended order is still suspended: its cancel is its end, and no cancel
    /// of it reaches the book.
    private void assertTheOrdersAreServed(final RawFixClient one, final RawFixClient two) throws IOException {
        one.send("F", "41=A|11=A-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        String cancelled = one.report("A-C", '4');
        assertThat(RawFixClient.value(cancelled, 41)).as("A's cancel names A: %s", cancelled).isEqualTo("A");
        assertThat(RawFixClient.value(cancelled, 1)).as("A's account").isEqualTo("ACC-A");
        assertThat(RawFixClient.value(cancelled, 14)).as("A's filled quantity").isEqualTo("30");
        assertThat(RawFixClient.value(cancelled, 97)).as("a new report is not marked").isEmpty();

        one.send("G", "41=D2|11=D3|55=AAPL|54=1|60=" + RawFixClient.now() + "|38=40|40=2|44=47.5|59=0|");
        String replaced = one.report("D3", '5');
        assertThat(RawFixClient.value(replaced, 41)).as("D2's replace names D2: %s", replaced).isEqualTo("D2");
        assertThat(RawFixClient.value(replaced, 1)).as("D's account").isEqualTo("ACC-D");

        newOrder(two, "s2", '2', 40, "47.5", "");
        two.report("s2", 'F');
        String filled = one.report("D3", 'F');
        assertThat(RawFixClient.value(filled, 14)).as("D3's filled quantity").isEqualTo("40");
        assertThat(RawFixClient.value(filled, 39)).as("D3 is filled").isEqualTo("2");

        one.send("F", "41=G|11=G-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        String expiring = one.report("G-C", '4');
        assertThat(RawFixClient.value(expiring, 432)).as("G's expiry as sent: %s", expiring).isEqualTo("20991231");

        one.send("F", "41=SUSP|11=SUSP-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        for (final String host : List.of("host-2", "host-3")) {
            AggregationReplicaSystemTest.awaitState(AggregationReplicaSystemTest.replicaDirectory(workDir, host),
                GatewayReadBackSystemTest::openOrders, List.of("NEW1 open 5", "NEW2 open 5"), RECORDS_TIMEOUT);
        }
        one.settle();
        assertThat(one.received().stream().filter(m -> RawFixClient.type(m).equals("9")
                && RawFixClient.value(m, 11).equals("SUSP-C")).toList())
            .as("the suspended order's cancel is not refused: the gateway knows the order").isEmpty();
    }

    /// Right after the Logon, before any new request: a `ClOrdID` that is in the logs is not sent to
    /// matching again, whether it is an open order's (A, D2, G), one that an open order had before
    /// its replace (D), a closed order's (E) or a cancel's own (E-C). One that is in no log is a new
    /// order. (On a running gateway a later cancel or replace takes the order's `ClOrdID` over and
    /// frees the earlier one, as before this task: so this is checked before the orders are served.)
    private static void assertTheLogsDecideWhatIsADuplicate(final RawFixClient one) throws IOException {
        for (final String used : List.of("A", "E", "E-C", "D", "D2", "G")) {
            newOrder(one, used, '1', 5, "40", "");
            String refused = one.await(m -> RawFixClient.type(m).equals("8") && RawFixClient.value(m, 11).equals(used)
                && RawFixClient.value(m, 150).equals("8") && RawFixClient.value(m, 97).isEmpty(),
                "the refusal of ClOrdID " + used + " sent again");
            assertThat(RawFixClient.value(refused, 58)).as("why %s is refused", used).contains("Duplicate ClOrdID");
        }
        // Sent again as a client's engine sends a request that it got no answer for (PossDupFlag=Y):
        // one whose ClOrdID is in the logs is not applied and not answered again; one that is in no
        // log (it never reached matching) is processed, and answered once.
        String again = "43=Y|122=" + RawFixClient.now() + "|";
        one.sendWithHeader("D", again, "11=A|55=AAPL|54=1|60=" + RawFixClient.now() + "|38=100|40=2|44=50|59=0|");
        one.sendWithHeader("D", again, "11=NEW2|55=AAPL|54=1|60=" + RawFixClient.now() + "|38=5|40=2|44=40|59=0|");
        one.report("NEW2", '0');
        newOrder(one, "NEW1", '1', 5, "40", "");
        one.report("NEW1", '0');
        one.settle();
        for (final String fresh : List.of("NEW1", "NEW2")) {
            assertThat(one.received().stream().filter(m -> RawFixClient.type(m).equals("8")
                    && RawFixClient.value(m, 11).equals(fresh) && RawFixClient.value(m, 150).equals("0")).toList())
                .as("the request %s, which is in no log, is processed once", fresh).hasSize(1);
        }
        assertThat(one.received().stream().filter(m -> RawFixClient.type(m).equals("8")
                && RawFixClient.value(m, 11).equals("A") && RawFixClient.value(m, 97).isEmpty()).toList())
            .as("answers to A after the Logon: its refusal as a duplicate, and nothing for its PossDup resend")
            .hasSize(1);
    }

    /// A later Logon to the same running gateway: the numbers continue from the gateway's own FIX
    /// store, and the reports since the logoff (the cancel on disconnect of the order that the
    /// participant left resting) arrive unmarked. (The second participant: the first one's ended
    /// suspended order still counts in its cancel on disconnect, T-0496.)
    private void assertALaterLogonContinues(final RawFixClient two, final int port) throws IOException {
        newOrder(two, "t1", '2', 5, "90", "");
        two.report("t1", '0');
        int next = two.nextSeqNum() + 1;
        two.logout();
        clients.remove(two);
        // The cancel on disconnect is done (a Logon is refused while it is under way).
        AggregationReplicaSystemTest.awaitState(AggregationReplicaSystemTest.replicaDirectory(workDir, "host-2"),
            GatewayReadBackSystemTest::openOrders, List.of("NEW1 open 5", "NEW2 open 5"), RECORDS_TIMEOUT);
        LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
        RawFixClient later = new RawFixClient(port, RawFixClient.FIX44, TWO, VENUE, next);
        clients.add(later);
        later.logon("");
        String cancelled = later.await(m -> RawFixClient.type(m).equals("8") && RawFixClient.value(m, 11).equals("t1")
            && RawFixClient.value(m, 150).equals("4"), "the cancel on disconnect of t1, at the next Logon");
        assertThat(RawFixClient.value(cancelled, 97)).as("a report that was never sent is not marked: %s", cancelled)
            .isEmpty();
        later.settle();
        assertThat(later.received().stream().filter(m -> RawFixClient.value(m, 97).equals("Y")).toList())
            .as("reports marked PossResend=Y at a later Logon to the same gateway").isEmpty();
    }

    /// Kills the gateway's process outright; its agent starts it again.
    private long killTheGateway(final OrchestratorProcessFixture fixture, final int port) {
        Long pid = OrchestratedVenue.pids(fixture, List.of(GATEWAY)).get(GATEWAY);
        assertThat(pid).as("the gateway's process").isNotNull();
        LOG.info("Killing the gateway's process {}", pid);
        OrchestratedVenue.kill(pid);
        OrchestratedVenue.awaitNotListening(port, BIND_TIMEOUT);
        return pid;
    }

    private RawFixClient logOn(final String compId, final int port) throws IOException {
        RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        clients.add(client);
        client.logon("141=Y|");
        return client;
    }

    private static void newOrder(final RawFixClient client, final String clOrdId, final char side, final int quantity,
            final String price, final String more) throws IOException {
        client.send("D", "11=" + clOrdId + "|55=AAPL|54=" + side + "|60=" + RawFixClient.now() + "|38=" + quantity
            + "|40=2|44=" + price + "|59=0|" + more);
    }

    /// The `ExecID`s of the reports that a shard's records made, in the order received: an `ExecID`
    /// that the gateway made itself has a full stop, or is a number.
    private static List<String> engineReports(final RawFixClient client) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8"))
            .map(m -> RawFixClient.value(m, 17)).filter(id -> id.length() == 20 && id.indexOf('.') < 0).toList();
    }

    /// The open orders of a replica's state, with their open quantities.
    private static List<String> openOrders(final OrderRecords state) {
        List<String> lines = new ArrayList<>();
        state.all().forEach(order -> lines.add(order.clOrdId() + " open " + order.openQuantity()
            + (order.suspended() ? " suspended" : "")));
        lines.sort(null);
        return lines;
    }

    /// Deploys Topology D with its two aggregation replicas.
    static OrchestratorProcessFixture deploy(final Path workDir, final int orderEntryPort,
            final List<MediaDriver> drivers) throws Exception {
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, settings(orderEntryPort));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-d.yaml"))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .coordinatorPort(SharedPortAllocator.allocate())
            .agentHost("host-1", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(0)))
            .agentHost("host-2", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(1)))
            .agentHost("host-3", SharedPortAllocator.allocate(), OrchestratedVenue.onDriver(drivers.get(2)))
            .coordinatorProperty("market.orchestrator.coordinator.aeron-base-port",
                String.valueOf(OrchestratedVenue.aeronBasePort()))
            .coordinatorProperty("market.orchestrator.coordinator.transport-root",
                workDir.resolve("transport").toString())
            .start();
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
            fixture.close();
            throw e;
        }
        return fixture;
    }

    /// The orchestrated venue's settings, with good-till-date and suspended orders, and cancel on
    /// disconnect for both sessions.
    private static String settings(final int orderEntryPort) {
        String settings = OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), null);
        assertThat(settings).contains("cancel-on-disconnect: false").contains("    exec-inst: []")
            .contains("    time-in-force: [DAY]");
        return settings.replace("cancel-on-disconnect: false", "cancel-on-disconnect: true")
            .replace("    time-in-force: [DAY]", "    time-in-force: [DAY, GTD]")
            .replace("    exec-inst: []", "    exec-inst: [SUSPEND]");
    }

    /// host-1 is lost: its agent and every process on it are killed (`kill -9`). The operator then
    /// binds the region's session to host-2, whose spare reads its state back and binds.
    static void loseHost1AndBindHost2(final OrchestratorProcessFixture fixture, final Map<String, Long> pids,
            final int orderEntryPort) {
        LOG.info("Losing host-1: its agent and its processes");
        fixture.killAgent("host-1");
        for (final Map.Entry<String, Long> process : pids.entrySet()) {
            if (process.getKey().startsWith("host-1:")) {
                OrchestratedVenue.kill(process.getValue());
            }
        }
        OrchestratedVenue.awaitNotListening(orderEntryPort, BIND_TIMEOUT);
        String bound = OrchestratedVenue.post(fixture.coordinatorBaseUrl() + "/coordinator/v1/session/bind",
            "{\"region\":\"us-east-test\",\"activeHostId\":\"host-2\",\"operator\":\"system-test\"}",
            fixture.bearerToken());
        assertThat(bound).contains("\"activeHostId\":\"host-2\"");
        OrchestratedVenue.awaitListening(orderEntryPort, BIND_TIMEOUT);
        LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
    }
}
