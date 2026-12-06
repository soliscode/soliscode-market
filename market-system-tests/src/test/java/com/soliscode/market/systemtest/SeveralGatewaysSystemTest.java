/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.aggregation.ShardSource;
import com.soliscode.market.api.BreachLimit;
import com.soliscode.market.api.CommandType;
import com.soliscode.market.cluster.ClusterCommandClient;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;
import com.soliscode.market.transport.inprocess.MutableMatchingCommand;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0522 (ADR 057) — several gateways, deployed by the orchestrator, each host its own agent and
/// media driver, simulated on this machine.
///
/// **Two gateways serve one firm** ([#twoGatewaysServeOneFirm], Topology C): `TESTOE1` is assigned to
/// gateway 1 (host-1) and `TESTOE2` to gateway 2 (host-2).
///
/// - Each session logs on to its own gateway; a Logon to the other is refused with a Logout that names
///   the right one.
/// - The two sessions trade with each other, and each gets its own reports from its own gateway.
/// - Under a burst from both at once, each session's own rules are exact on its gateway: of twenty
///   resting orders, exactly as many as its open-exposure limit holds are accepted, and a `ClOrdID`
///   sent twice is accepted once.
/// - Gateway 2 is killed and started again by its agent; its session logs on again and trades.
/// - Every order id that reached the logs (in every acknowledgement and fill) is distinct, and its top
///   16 bits are the producer, the gateway that took it.
///
/// **An old active waits as a spare** ([#anOldActiveStartedAgainAfterATakeoverWaitsAsASpare], Topology
/// D): the operator binds the gateway to host-2 while host-1 is up. The spare reads back, which fences
/// host-1; host-1 exits with status 71, which its agent does not count as a crash, and starts it again.
/// Started again, it reads that the binding names host-2, and waits: it does not take the gateway
/// back, its port stays closed, and host-2 goes on serving.
@Tag("system")
class SeveralGatewaysSystemTest {

    static final List<String> TWO_GATEWAYS = List.of(
        "host-1:session-active", "host-1:admin-active", "host-1:matching-member", "host-1:market-data-primary",
        "host-2:session-active", "host-2:matching-member", "host-2:market-data-standby",
        "host-2:aggregation-replica", "host-3:matching-member", "host-3:aggregation-replica");

    private static final Logger LOG = LoggerFactory.getLogger(SeveralGatewaysSystemTest.class);
    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(180);
    private static final Duration BIND_TIMEOUT = Duration.ofSeconds(120);
    private static final String VENUE = "TESTMARKET";
    private static final String ONE = "TESTOE1";
    private static final String TWO = "TESTOE2";
    /// Each session's open-exposure limit holds five resting orders of 10 at 50 ($500 each, NV-1).
    private static final int HELD = 5;
    /// Each session's throttle: a bucket of this many orders, refilled by one a second.
    private static final int BUCKET = 12;
    /// The gateways' bound on the age of their copy of the totals (`market.session.firm-totals.max-age`).
    private static final Duration MAX_AGE = Duration.ofSeconds(1);
    /// T-0584: the firm-wide open-exposure limit of the overshoot test, in orders of 10 at 50: below each
    /// session's own [#HELD], so that the firm's limit is the one that refuses.
    private static final int FIRM_HELD = 3;
    /// T-0587: the bound on a breach level's reaching both gateways, and on a copy's being fresh.
    private static final Duration ACTION_TIMEOUT = Duration.ofSeconds(30);
    /// T-0587: the refusal of a new order of firm 1 under `reject-new` and `cancel-all`.
    private static final String REFUSED = "Breach level: firm 1: new orders refused";
    /// T-0587: the firm-resting-orders levels of the breach-level test, above 100 % and 160 % of the limit.
    private static final String BREACH_LEVELS = "    breach-levels:\n"
        + "      firm-resting-orders:\n"
        + "        - { at: 100, action: reject-new, release: operator }\n"
        + "        - { at: 160, action: cancel-all, release: operator }\n";

    /// T-0588: the producer id of the test's own release (no gateway of the deployment has it).
    private static final int RELEASE_PRODUCER = 3_000;

    private final Path workDir = Path.of("/tmp/several-gateways-orchestrated");
    /// T-0584: the firm's open-exposure limit, in orders of 10 at 50; 0 for the overlay's own.
    private int firmLimitOrders;
    /// T-0587: the firm's resting-orders limit (Rule R-2's firm layer), with the breach levels of
    /// [#BREACH_LEVELS]; 0 for neither.
    private int firmRestingLimit;
    private final List<MediaDriver> drivers = new ArrayList<>();
    private final List<RawFixClient> clients = new ArrayList<>();
    private @Nullable OrchestratorProcessFixture orchestrator;
    private List<String> processes = List.of();
    private Map<String, Long> pids = Map.of();

    @AfterEach
    void teardown() {
        for (final RawFixClient client : clients) {
            try { client.close(); } catch (final IOException ignored) { /* best effort */ }
        }
        OrchestratorProcessFixture fixture = orchestrator;
        List<Long> running = new ArrayList<>(pids.values());
        try {
            if (fixture != null) {
                for (final String process : processes) {
                    try {
                        running.addAll(OrchestratedVenue.pids(fixture, List.of(process)).values());
                    } catch (final RuntimeException e) {
                        LOG.info("{}'s process id was not read at the teardown", process);
                    }
                }
                OrchestratedVenue.stopAll(fixture, processes);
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
        pids = Map.of();
        firmLimitOrders = 0; // T-0593: the module's test instances are per class, so this would carry over
        firmRestingLimit = 0;
    }

    @Test
    @DisplayName("two gateways serve one firm, each session's rules are exact under load, and order ids never repeat")
    void twoGatewaysServeOneFirm() throws Exception {
        int portOne = SharedPortAllocator.allocate();
        int portTwo = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy("topology-c-two-gateways.yaml", "gatewayTwoPort", portOne,
            portTwo, TWO_GATEWAYS);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);

        assertALogonToTheOtherGatewayIsRefused(TWO, portOne, 2);
        assertALogonToTheOtherGatewayIsRefused(ONE, portTwo, 1);
        RawFixClient one = logOn(ONE, portOne);
        RawFixClient two = logOn(TWO, portTwo);

        // A trade between the two gateways' sessions: each gets its own fill from its own gateway.
        newOrder(one, "S1", '2', 10, "60");
        one.report("S1", '0');
        newOrder(two, "B1", '1', 10, "60");
        two.report("B1", 'F');
        one.report("S1", 'F');

        // A burst from both at once: each session's open exposure and ClOrdIDs are its gateway's, exactly.
        long burstStarted = System.nanoTime();
        newOrder(two, "R2-0", '1', 10, "50");
        newOrder(two, "R2-0", '1', 10, "49"); // the ClOrdID again, at once
        for (int i = 0; i < 20; i++) {
            newOrder(one, "R1-" + i, '1', 10, "50");
            if (i > 0) {
                newOrder(two, "R2-" + i, '1', 10, "50");
            }
        }
        one.settle();
        two.settle();
        long refills = (System.nanoTime() - burstStarted + 999_999_999L) / 1_000_000_000L;
        // Each session's throttle is its own gateway's: of its burst, at most its bucket and the refills
        // since pass, and every other one is refused for the rate, exactly.
        for (final RawFixClient client : List.of(one, two)) {
            String prefix = client == one ? "R1-" : "R2-";
            long sent = 20 + (client == one ? 0 : 1);
            long throttled = refusedFor(client, prefix, "rate");
            // Its one earlier order (S1 or B1) may not have been refilled by the burst's start.
            assertThat(throttled).as("%s's orders refused for the rate", prefix)
                .isBetween(sent - BUCKET - refills, sent - BUCKET + 1);
            assertThat(accepted(client, prefix) + refusedFor(client, prefix, "")).as("every order answered once")
                .isEqualTo(sent);
        }
        // T-0593: the refusals' texts are in the message, so that a failure says what refused them.
        assertThat(accepted(one, "R1-")).as("%s's resting orders within its exposure limit; refusals %s", ONE,
            refusals(one, "R1-")).isEqualTo(HELD);
        assertThat(accepted(two, "R2-")).as("%s's resting orders within its exposure limit; refusals %s", TWO,
            refusals(two, "R2-")).isEqualTo(HELD);
        assertThat(acceptedExactly(two, "R2-0")).as("R2-0 is accepted once").isEqualTo(1);
        assertThat(refused(two, "R2-0")).as("and its second sending refused").isEqualTo(1);
        // Room for the trade after the restart: each session cancels one resting order.
        one.send("F", "41=R1-0|11=R1-0-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        one.report("R1-0-C", '4');
        two.send("F", "41=R2-0|11=R2-0-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        two.report("R2-0-C", '4');

        // Gateway 2 is killed and started again by its agent: its session logs on again and trades.
        Long old = OrchestratedVenue.pids(fixture, List.of("host-2:session-active")).get("host-2:session-active");
        assertThat(old).isNotNull();
        OrchestratedVenue.kill(old);
        OrchestratedVenue.awaitNotListening(portTwo, BIND_TIMEOUT);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);
        clients.remove(two);
        two.close();
        RawFixClient again = logOn(TWO, portTwo);
        newOrder(one, "S2", '2', 1, "60"); // within the room left
        one.report("S2", '0');
        newOrder(again, "B2", '1', 1, "60");
        again.report("B2", 'F');
        one.report("S2", 'F');

        Set<String> orderIds = new HashSet<>();
        List<String> all = new ArrayList<>();
        for (final RawFixClient client : List.of(one, two, again)) {
            client.received().stream().filter(m -> RawFixClient.type(m).equals("8"))
                .filter(m -> !RawFixClient.value(m, 97).equals("Y"))
                .filter(m -> "0F".indexOf(RawFixClient.value(m, 150).charAt(0)) >= 0)
                .forEach(m -> {
                    String id = RawFixClient.value(m, 37) + "/" + RawFixClient.value(m, 11);
                    all.add(id);
                    orderIds.add(id);
                    long orderId = Long.parseLong(RawFixClient.value(m, 37));
                    long producer = orderId >>> 48;
                    assertThat(producer).as("the producer of %s, the gateway of %s", m, RawFixClient.value(m, 49))
                        .isEqualTo(client == one ? 1L : 2L);
                });
        }
        Map<String, List<String>> byOrderId = new java.util.TreeMap<>();
        for (final String id : orderIds) {
            byOrderId.computeIfAbsent(id.substring(0, id.indexOf('/')), k -> new ArrayList<>()).add(id);
        }
        assertThat(byOrderId.values()).as("no two orders have one id, across both gateways and a restart")
            .allMatch(ids -> ids.size() == 1);
        assertThat(byOrderId).as("the orders seen").hasSizeGreaterThanOrEqualTo(2 * HELD + 4);
        LOG.info("Order ids seen: {} reports, {} orders", all.size(), byOrderId.size());
    }

    /// T-0584 (ADR 058, sections 5 and 6): a firm with a session on each gateway, and a firm-wide open
    /// exposure limit of [#FIRM_HELD] orders (each session's own limit is [#HELD]). Both replicas are
    /// paused (SIGSTOP), so no publication reaches either gateway's copy of the other's totals.
    ///
    /// - **Within the age bound** each gateway admits its own [#FIRM_HELD] orders, counting the other's as the
    ///   last publication had them: the firm holds twice its limit. The overshoot is exactly what the
    ///   other gateway admitted while the copies were behind, and every one of those orders was sent
    ///   within the bound of the pause.
    /// - **Past the bound** an order that adds exposure for the firm is rejected on both gateways for
    ///   the stale copy.
    /// - **Once the replicas go on** and the copies hold the other gateway's orders, the next order is
    ///   rejected on both gateways for the firm's limit.
    @Test
    @DisplayName("a firm on two gateways passes its firm-wide limit only by what was sent while the totals were "
            + "behind, then a stale copy rejects, then the limit applies on both")
    void aFirmOnTwoGatewaysOvershootsOnlyWhileTheTotalsAreBehind() throws Exception {
        firmLimitOrders = FIRM_HELD;
        int portOne = SharedPortAllocator.allocate();
        int portTwo = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy("topology-c-two-gateways.yaml", "gatewayTwoPort", portOne,
            portTwo, TWO_GATEWAYS);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);
        RawFixClient one = logOn(ONE, portOne);
        RawFixClient two = logOn(TWO, portTwo);
        // The copies are fresh: an order on each gateway is admitted, then cancelled.
        for (final RawFixClient client : List.of(one, two)) {
            String id = client == one ? "W1" : "W2";
            newOrder(client, id, '1', 10, "50");
            client.report(id, '0');
            client.send("F", "41=" + id + "|11=" + id + "-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
            client.report(id + "-C", '4');
        }
        LockSupport.parkNanos(Duration.ofSeconds(2).toNanos()); // both copies hold the cancels

        List<Long> replicas = new ArrayList<>(OrchestratedVenue.pids(fixture,
            List.of("host-2:aggregation-replica", "host-3:aggregation-replica")).values());
        assertThat(replicas).hasSize(2);
        long paused = System.nanoTime();
        replicas.forEach(pid -> signal(pid, "STOP"));
        try {
            for (int i = 0; i < FIRM_HELD; i++) {
                newOrder(one, "F1-" + i, '1', 10, "50");
                newOrder(two, "F2-" + i, '1', 10, "50");
            }
            for (int i = 0; i < FIRM_HELD; i++) {
                one.report("F1-" + i, '0');
                two.report("F2-" + i, '0');
            }
            long window = System.nanoTime() - paused;
            assertThat(Duration.ofNanos(window)).as("every order admitted within the bound of the pause")
                .isLessThan(MAX_AGE);
            // Admitted: FIRM_HELD on each, twice the firm's limit: the overshoot is the other gateway's.
            assertThat(accepted(one, "F1-") + accepted(two, "F2-")).as("admitted while the totals were behind")
                .isEqualTo(2L * FIRM_HELD);

            LockSupport.parkNanos(MAX_AGE.plusMillis(500).toNanos());
            newOrder(one, "S1-0", '1', 10, "50");
            newOrder(two, "S2-0", '1', 10, "50");
            assertThat(RawFixClient.value(one.report("S1-0", '8'), 58)).contains("older than the bound");
            assertThat(RawFixClient.value(two.report("S2-0", '8'), 58)).contains("older than the bound");
        } finally {
            replicas.forEach(pid -> signal(pid, "CONT"));
        }
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos()); // the copies hold the other gateway's orders
        newOrder(one, "L1-0", '1', 10, "50");
        newOrder(two, "L2-0", '1', 10, "50");
        assertThat(RawFixClient.value(one.report("L1-0", '8'), 58)).contains("Firm open exposure limit exceeded");
        assertThat(RawFixClient.value(two.report("L2-0", '8'), 58)).contains("Firm open exposure limit exceeded");
    }

    /// T-0587 (ADR 059, "Tests, by acceptance box", box 2, without the admin path, which an orchestrated
    /// cluster does not have yet, #594): a firm with a session on each gateway, a firm-wide resting-orders
    /// limit of [#FIRM_HELD] (Rule R-2's firm layer), and the levels of [#BREACH_LEVELS] on it: above 100 %
    /// `reject-new` and above 160 % `cancel-all`, each released by an operator. R6's overshoot takes the
    /// firm past both: both replicas are paused (SIGSTOP), so that each gateway admits its own
    /// [#FIRM_HELD] orders, counting the other's as the last publication had them; the firm rests 6 of 3.
    ///
    /// - While the replicas are paused, the deciding replica (T-0588) reads nothing: no level.
    /// - Once the replicas go on, it reads 6 of 3 and sets both: on both gateways the firm is at `cancel-all`,
    ///   every one of its resting orders is cancelled, and a new order is refused for the breach level
    ///   although the firm rests nothing (an operator level outlives the fall).
    /// - Gateway 2 is killed and started again: it reads the level back and still refuses.
    @Test
    @DisplayName("a firm past its breach levels by R6's overshoot is cancelled and refused on both gateways, "
            + "and on a gateway started again")
    void aFirmPastItsBreachLevelsIsCancelledAndRefusedOnBothGateways() throws Exception {
        firmRestingLimit = FIRM_HELD;
        int portOne = SharedPortAllocator.allocate();
        int portTwo = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy("topology-c-two-gateways.yaml", "gatewayTwoPort", portOne,
            portTwo, TWO_GATEWAYS);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);
        RawFixClient one = logOn(ONE, portOne);
        RawFixClient two = logOn(TWO, portTwo);
        // #595: an order right after the start can be refused for a stale copy: each gateway admits one
        // first (then it is cancelled), so that its copy is fresh.
        awaitFresh(one, "W1-");
        awaitFresh(two, "W2-");
        LockSupport.parkNanos(Duration.ofSeconds(2).toNanos()); // both copies hold the cancels

        List<Long> replicas = new ArrayList<>(OrchestratedVenue.pids(fixture,
            List.of("host-2:aggregation-replica", "host-3:aggregation-replica")).values());
        assertThat(replicas).hasSize(2);
        long[] marks = {logSize(1), logSize(2)};
        long paused = System.nanoTime();
        replicas.forEach(pid -> signal(pid, "STOP"));
        try {
            for (int i = 0; i < FIRM_HELD; i++) {
                newOrder(one, "F1-" + i, '1', 10, "50");
                newOrder(two, "F2-" + i, '1', 10, "50");
            }
            for (int i = 0; i < FIRM_HELD; i++) {
                one.report("F1-" + i, '0');
                two.report("F2-" + i, '0');
            }
            assertThat(Duration.ofNanos(System.nanoTime() - paused)).as("every order admitted within the bound")
                .isLessThan(MAX_AGE);
            assertThat(logSince(1, marks[0])).as("no level while the copies are behind")
                .doesNotContain("Breach level: firm 1 is now at");
        } finally {
            replicas.forEach(pid -> signal(pid, "CONT"));
        }

        // The copies hold the other gateway's orders: 6 of 3 (200 %), both levels; cancel-all on both.
        awaitLogLine(1, marks[0], "Breach level: firm 1 is now at CANCEL_ALL ");
        awaitLogLine(2, marks[1], "Breach level: firm 1 is now at CANCEL_ALL ");
        for (int i = 0; i < FIRM_HELD; i++) {
            one.report("F1-" + i, '4');
            two.report("F2-" + i, '4');
        }
        assertThat(logSince(awaitHolder(), 0L)).as("the deciding replica's levels (T-0588)")
            .contains("Breach level set: firm 1 ", "(above 100 %, REJECT_NEW", "(above 160 %, CANCEL_ALL");
        assertThat(firstAnswerNotStale(one, "R1-")).as("on gateway 1").isEqualTo(REFUSED);
        assertThat(firstAnswerNotStale(two, "R2-")).as("on gateway 2").isEqualTo(REFUSED);

        // Gateway 2 is killed and started again while the level holds: it reads it back and still refuses.
        Long old = OrchestratedVenue.pids(fixture, List.of("host-2:session-active")).get("host-2:session-active");
        assertThat(old).isNotNull();
        OrchestratedVenue.kill(old);
        OrchestratedVenue.awaitNotListening(portTwo, BIND_TIMEOUT);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);
        clients.remove(two);
        two.close();
        RawFixClient again = logOn(TWO, portTwo);
        assertThat(firstAnswerNotStale(again, "A2-")).as("on gateway 2, started again").isEqualTo(REFUSED);
        assertThat(firstAnswerNotStale(one, "A1-")).as("on gateway 1, the firm resting nothing").isEqualTo(REFUSED);
    }

    /// T-0588 (ADR 060, acceptance box 1, end to end): the deciding replica's lease moves, the new holder
    /// decides, and an operator's release reaches it through shard 0's log.
    ///
    /// - One replica takes the lease. It is paused (SIGSTOP) for longer than the lease's time to live: the
    ///   other replica takes the lease, fences it in each shard (a higher token) and takes up the shards'
    ///   states. Let go, the old holder learns that it lost the lease, or was fenced, and decides no more.
    /// - R6's overshoot, as in [#aFirmPastItsBreachLevelsIsCancelledAndRefusedOnBothGateways]: the new
    ///   holder sets both levels, and the old one sets none.
    /// - A `BREACH_RELEASE` is put in shard 0's log, as a gateway's admin sends it (an orchestrated cluster
    ///   has no admin path to a gateway yet, #594; the gateway's part is `BreachDecisionTest`'s). The new
    ///   holder applies it: the firm, whose orders the level cancelled, rests nothing, so both levels end on
    ///   both gateways, and the firm trades again.
    @Test
    @DisplayName("T-0588: the deciding lease moves to the other replica, which fences the old holder and decides; "
            + "a release in shard 0's log reaches it")
    void theDecidingLeaseMovesAndTheNewHolderDecides() throws Exception {
        firmRestingLimit = FIRM_HELD;
        int portOne = SharedPortAllocator.allocate();
        int portTwo = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy("topology-c-two-gateways.yaml", "gatewayTwoPort", portOne,
            portTwo, TWO_GATEWAYS);
        OrchestratedVenue.awaitListening(portTwo, BIND_TIMEOUT);
        RawFixClient one = logOn(ONE, portOne);
        RawFixClient two = logOn(TWO, portTwo);
        awaitFresh(one, "W1-");
        awaitFresh(two, "W2-");

        int holder = awaitHolder();
        int other = holder == 2 ? 3 : 2;
        long[] marks = {logSize(holder), logSize(other)};
        long holderPid = OrchestratedVenue.pids(fixture, List.of("host-" + holder + ":aggregation-replica"))
            .get("host-" + holder + ":aggregation-replica");
        signal(holderPid, "STOP");
        try {
            awaitLogLine(other, marks[1], "took the deciding lease");
            awaitLogLine(other, marks[1], "this replica decides (holding");
        } finally {
            signal(holderPid, "CONT");
        }
        awaitLogLine(holder, marks[0], "as the decider has ended");
        assertThat(logSince(holder, marks[0])).as("the old holder lost the lease, a shard fenced it, or its steps "
                + "stalled while it was paused: whichever its decider's thread saw first")
            .containsAnyOf("was not renewed", "has ended (lease", "fenced this replica", "has stopped stepping");

        // R6's overshoot: the new holder sets both levels.
        awaitFresh(one, "V1-");
        awaitFresh(two, "V2-");
        LockSupport.parkNanos(Duration.ofSeconds(2).toNanos());
        List<Long> replicas = new ArrayList<>(OrchestratedVenue.pids(fixture,
            List.of("host-2:aggregation-replica", "host-3:aggregation-replica")).values());
        long[] gateways = {logSize(1), logSize(2)};
        long[] deciders = {logSize(holder), logSize(other)};
        replicas.forEach(pid -> signal(pid, "STOP"));
        try {
            for (int i = 0; i < FIRM_HELD; i++) {
                newOrder(one, "F1-" + i, '1', 10, "50");
                newOrder(two, "F2-" + i, '1', 10, "50");
            }
            for (int i = 0; i < FIRM_HELD; i++) {
                one.report("F1-" + i, '0');
                two.report("F2-" + i, '0');
            }
        } finally {
            replicas.forEach(pid -> signal(pid, "CONT"));
        }
        awaitLogLine(1, gateways[0], "Breach level: firm 1 is now at CANCEL_ALL ");
        awaitLogLine(2, gateways[1], "Breach level: firm 1 is now at CANCEL_ALL ");
        assertThat(logSince(other, deciders[1])).as("the new holder decided")
            .contains("Breach level set: firm 1 ", "(above 160 %, CANCEL_ALL");
        assertThat(logSince(holder, deciders[0])).as("the old holder decides no more")
            .doesNotContain("Breach level set: firm 1 ");
        for (int i = 0; i < FIRM_HELD; i++) {
            one.report("F1-" + i, '4');
            two.report("F2-" + i, '4');
        }
        assertThat(firstAnswerNotStale(one, "R1-")).isEqualTo(REFUSED);

        // An operator's release in shard 0's log: the firm rests nothing, so both levels end everywhere.
        long[] released = {logSize(1), logSize(2), logSize(other)};
        releaseThroughShardZero();
        awaitLogLine(other, released[2], "the operator's release of shard 0's record");
        awaitLogLine(1, released[0], "Breach level: firm 1 is now at NONE");
        awaitLogLine(2, released[1], "Breach level: firm 1 is now at NONE");
        awaitFresh(one, "N1-");
        awaitFresh(two, "N2-");
    }

    /// T-0588: which replica's host holds the deciding lease: the first whose log says it took it.
    private int awaitHolder() throws IOException {
        long deadline = System.nanoTime() + ACTION_TIMEOUT.toNanos();
        while (true) {
            for (final int host : new int[] {2, 3}) {
                if (logSince(host, 0L).contains("this replica decides (holding")) {
                    return host;
                }
            }
            assertThat(System.nanoTime()).as("a replica holds the deciding lease").isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
    }

    /// T-0588: a `BREACH_RELEASE` of firm 1's resting-orders levels, put in shard 0's log by a producer of
    /// the test's own (as a gateway's admin sends it), on a media driver of its own.
    private void releaseThroughShardZero() {
        MediaDriver driver = OrchestratedVenue.launchDriver("several-gateways-release");
        drivers.add(driver);
        String ingress = new ShardSource(List.of("127.0.0.1", "127.0.0.1", "127.0.0.1"),
            OrchestratedVenue.aeronBasePort() + 500).ingressEndpoints();
        try (ClusterCommandClient client = ClusterCommandClient.connect(driver.aeronDirectoryName(), ingress,
                "aeron:udp?endpoint=localhost:0", 4270, RELEASE_PRODUCER, 16, 1_000_000_000L,
                (request, outcome, command) -> { })) {
            client.send(new MutableMatchingCommand().commandType(CommandType.BREACH_RELEASE.wireValue())
                .instrumentId(-1).firmId(1).side(BreachLimit.FIRM_RESTING_ORDERS.wireValue()).clOrdId(""));
            long deadline = System.nanoTime() + ACTION_TIMEOUT.toNanos();
            while (client.unacknowledged() > 0) {
                assertThat(System.nanoTime()).as("the release applied in shard 0").isLessThan(deadline);
                if (client.poll() == 0) {
                    LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
                }
            }
        }
    }

    /// T-0587: the overlay with the firm's resting-orders limit and the levels of [#BREACH_LEVELS] on it.
    private static String withBreachLevels(final String settings, final int restingLimit) {
        assertThat(settings).contains("  risk:\n").doesNotContain("\n  pre-trade:");
        return settings.replace("  risk:\n", "  pre-trade: { max-firm-resting-orders: " + restingLimit + " }\n"
            + "  risk:\n" + BREACH_LEVELS);
    }

    /// T-0587, #595: sends orders of 10 at 50 until one is admitted (each refused only for a stale copy),
    /// and cancels it.
    private static void awaitFresh(final RawFixClient client, final String prefix) throws IOException {
        long deadline = System.nanoTime() + ACTION_TIMEOUT.toNanos();
        List<String> refusals = new ArrayList<>();
        for (int i = 0; ; i++) {
            String id = prefix + i;
            newOrder(client, id, '1', 10, "50");
            String answer = answer(client, id);
            if (RawFixClient.value(answer, 150).equals("0")) {
                client.send("F", "41=" + id + "|11=" + id + "-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
                client.report(id + "-C", '4');
                return;
            }
            refusals.add(RawFixClient.value(answer, 58));
            assertThat(refusals).as("%s: refused only while the copy is stale", prefix)
                .allMatch(text -> text.contains("older than the bound"));
            assertThat(System.nanoTime()).as("%s admitted; refusals %s", prefix, refusals).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
    }

    /// T-0587, #595: sends orders of 10 at 50 until one is answered other than for a stale copy, and returns
    /// that answer's text; the answer must be a refusal.
    private static String firstAnswerNotStale(final RawFixClient client, final String prefix) throws IOException {
        long deadline = System.nanoTime() + ACTION_TIMEOUT.toNanos();
        for (int i = 0; ; i++) {
            String id = prefix + i;
            newOrder(client, id, '1', 10, "50");
            String answer = answer(client, id);
            String text = RawFixClient.value(answer, 58);
            if (!text.contains("older than the bound")) {
                assertThat(RawFixClient.value(answer, 150)).as("%s refused: %s", id, answer).isEqualTo("8");
                return text;
            }
            assertThat(System.nanoTime()).as("%s answered for a fresh copy", prefix).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
    }

    /// The first acknowledgement or refusal of the new order `clOrdId`.
    private static String answer(final RawFixClient client, final String clOrdId) {
        return client.await(m -> RawFixClient.type(m).equals("8") && RawFixClient.value(m, 11).equals(clOrdId)
            && RawFixClient.value(m, 150).matches("[08]"), "the answer to " + clOrdId);
    }

    /// The length of host `host`'s agent log, which holds its venue processes' output.
    private long logSize(final int host) throws IOException {
        return Files.size(workDir.resolve("agent-host-" + host + ".log"));
    }

    /// Waits, within [#ACTION_TIMEOUT], until host `host`'s agent log has `line` after `mark`.
    private void awaitLogLine(final int host, final long mark, final String line) throws IOException {
        long deadline = System.nanoTime() + ACTION_TIMEOUT.toNanos();
        while (!logSince(host, mark).contains(line)) {
            assertThat(System.nanoTime()).as("\"%s\" in host-%d's log", line, host).isLessThan(deadline);
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
    }

    /// What host `host`'s agent log has had written since `mark`.
    private String logSince(final int host, final long mark) throws IOException {
        byte[] all = Files.readAllBytes(workDir.resolve("agent-host-" + host + ".log"));
        int from = (int) Math.min(mark, all.length);
        return new String(all, from, all.length - from, StandardCharsets.UTF_8);
    }

    private static void signal(final long pid, final String signal) {
        try {
            Process kill = new ProcessBuilder("kill", "-" + signal, Long.toString(pid)).inheritIO().start();
            assertThat(kill.waitFor()).as("kill -%s %d", signal, pid).isZero();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("an old active started again after a takeover waits as a spare and does not take the gateway back")
    void anOldActiveStartedAgainAfterATakeoverWaitsAsASpare() throws Exception {
        int port = SharedPortAllocator.allocate();
        int sparePort = SharedPortAllocator.allocate();
        OrchestratorProcessFixture fixture = deploy("topology-d-spare-port.yaml", "spareOrderEntryPort", port,
            sparePort, GatewayReadBackSystemTest.VENUE_PROCESSES);
        Long first = OrchestratedVenue.pids(fixture, List.of("host-1:session-active")).get("host-1:session-active");
        RawFixClient one = logOn(ONE, port);
        newOrder(one, "O1", '1', 10, "50");
        String firstAck = one.report("O1", '0');

        // The operator binds the gateway to host-2 while host-1 is up.
        String bound = OrchestratedVenue.post(fixture.coordinatorBaseUrl() + "/coordinator/v1/session/bind",
            "{\"region\":\"us-east-test\",\"activeHostId\":\"host-2\",\"operator\":\"system-test\"}",
            fixture.bearerToken());
        assertThat(bound).contains("\"activeHostId\":\"host-2\"");
        OrchestratedVenue.awaitListening(sparePort, BIND_TIMEOUT);
        OrchestratedVenue.awaitNotListening(port, BIND_TIMEOUT);

        // host-1 was fenced: status 71, not counted; its agent starts it again, and it waits.
        Path agentLog = workDir.resolve("agent-host-1.log");
        awaitLine(agentLog, "exited fenced (status 71); restarting, not counted towards the circuit breaker");
        long deadline = System.nanoTime() + BIND_TIMEOUT.toNanos();
        Long restarted = first;
        while (System.nanoTime() < deadline && (restarted == null || restarted.equals(first))) {
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
            restarted = OrchestratedVenue.pids(fixture, List.of("host-1:session-active")).get("host-1:session-active");
        }
        assertThat(restarted).as("host-1's session process, started again").isNotNull().isNotEqualTo(first);
        awaitLine(agentLog, "active binding names host-2; staying unbound");
        LockSupport.parkNanos(Duration.ofSeconds(10).toNanos());
        assertThat(OrchestratedVenue.listening(port)).as("the old active does not take the gateway back").isFalse();
        assertThat(Files.readString(agentLog)).as("its agent's breaker").doesNotContain("Circuit OPEN for role");

        // host-2 is not fenced: its session serves the order and a new one.
        RawFixClient moved = logOn(ONE, sparePort);
        moved.send("F", "41=O1|11=O1-C|55=AAPL|54=1|60=" + RawFixClient.now() + "|");
        moved.report("O1-C", '4');
        newOrder(moved, "O2", '1', 10, "50");
        String secondAck = moved.report("O2", '0');
        long before = Long.parseLong(RawFixClient.value(firstAck, 37));
        long after = Long.parseLong(RawFixClient.value(secondAck, 37));
        assertThat(after).as("an order id after the takeover is not one from before it").isNotEqualTo(before);
        assertThat(List.of(before >>> 48, after >>> 48)).as("both are gateway 1's, its producer").containsOnly(1L);
    }

    private OrchestratorProcessFixture deploy(final String manifest, final String portToken, final int port,
            final int otherPort, final List<String> venueProcesses) throws IOException, InterruptedException {
        OrchestratedVenue.cleanWorkDir(workDir);
        for (final String host : List.of("host-1", "host-2", "host-3")) {
            drivers.add(OrchestratedVenue.launchDriver("several-gateways-" + host));
        }
        Path overlay = workDir.resolve("overlay.yml");
        String settings = settings(port, manifest.contains("two-gateways"), firmLimitOrders);
        Files.writeString(overlay, firmRestingLimit > 0 ? withBreachLevels(settings, firmRestingLimit) : settings);
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", manifest))
            .marketAppJar(OrchestratedVenue.bootJar("market-app"))
            .orchestratorJar(OrchestratedVenue.bootJar("market-orchestrator"))
            .workDir(workDir)
            .configOverlay(overlay)
            .token(portToken, String.valueOf(otherPort))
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
        processes = venueProcesses;
        try {
            OrchestratedVenue.awaitDeployCompleted(fixture, OrchestratedVenue.applyManifest(fixture), DEPLOY_TIMEOUT);
            OrchestratedVenue.awaitListening(port, BIND_TIMEOUT);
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
        pids = OrchestratedVenue.pids(fixture, venueProcesses);
        return fixture;
    }

    /// The orchestrated venue's settings: with two gateways `TESTOE2` is gateway 2's; each session's open
    /// exposure holds [#HELD] resting orders of 10 at 50.
    private static String settings(final int orderEntryPort, final boolean twoGateways, final int firmLimit) {
        String settings = OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), null);
        assertThat(settings).contains("    max-open-exposure: 10000000000000")
            .contains("        - target-comp-id: TESTOE2\n");
        assertThat(settings).contains("  rate-limit: { enabled: false }");
        String limited = settings.replace("    max-open-exposure: 10000000000000",
                "    max-open-exposure: " + (HELD * 10 * 50 * 10_000L));
        if (firmLimit > 0) {
            assertThat(limited).contains("    max-firm-open-exposure: 10000000000000");
            limited = limited.replace("    max-firm-open-exposure: 10000000000000",
                "    max-firm-open-exposure: " + (firmLimit * 10 * 50 * 10_000L));
        }
        limited = limited.replace("  rate-limit: { enabled: false }",
            "  rate-limit: { enabled: true, session: { capacity: " + BUCKET + ", refill-per-second: 1 } }");
        return !twoGateways ? limited : limited.replace("        - target-comp-id: TESTOE2\n",
                "        - target-comp-id: TESTOE2\n          gateway: 2\n");
    }

    private void assertALogonToTheOtherGatewayIsRefused(final String compId, final int port, final int gateway)
            throws IOException {
        RawFixClient wrong = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        try {
            wrong.send("A", "98=0|108=30|141=Y|");
            String reply = wrong.await(m -> RawFixClient.type(m).equals("A") || RawFixClient.type(m).equals("5"),
                "the answer to a Logon on the other gateway");
            assertThat(RawFixClient.type(reply)).as("refused: %s", reply).isEqualTo("5");
            assertThat(RawFixClient.value(reply, 58)).contains("is served by gateway " + gateway);
        } finally {
            wrong.close();
        }
    }

    private RawFixClient logOn(final String compId, final int port) throws IOException {
        RawFixClient client = new RawFixClient(port, RawFixClient.FIX44, compId, VENUE, 1);
        clients.add(client);
        client.logon("141=Y|");
        return client;
    }

    private static void newOrder(final RawFixClient client, final String clOrdId, final char side,
            final int quantity, final String price) throws IOException {
        client.send("D", "11=" + clOrdId + "|55=AAPL|54=" + side + "|60=" + RawFixClient.now() + "|38=" + quantity
            + "|40=2|44=" + price + "|59=0|");
    }

    /// The new orders acknowledged whose `ClOrdID` starts with `prefix`.
    private static long accepted(final RawFixClient client, final String prefix) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("0") && RawFixClient.value(m, 11).startsWith(prefix)).count();
    }

    /// The new orders acknowledged with this exact `ClOrdID`.
    private static long acceptedExactly(final RawFixClient client, final String clOrdId) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("0") && RawFixClient.value(m, 11).equals(clOrdId)).count();
    }

    /// The new orders refused whose `ClOrdID` starts with `prefix` and whose text has `text` (any case).
    private static long refusedFor(final RawFixClient client, final String prefix, final String text) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("8") && RawFixClient.value(m, 11).startsWith(prefix)
            && RawFixClient.value(m, 58).toLowerCase(java.util.Locale.ROOT).contains(text)).count();
    }

    /// The texts of the new orders refused whose `ClOrdID` starts with `prefix`, in order.
    private static List<String> refusals(final RawFixClient client, final String prefix) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("8") && RawFixClient.value(m, 11).startsWith(prefix))
            .map(m -> RawFixClient.value(m, 11) + ": " + RawFixClient.value(m, 58)).toList();
    }

    /// The new orders refused with this exact `ClOrdID`.
    private static long refused(final RawFixClient client, final String clOrdId) {
        return client.received().stream().filter(m -> RawFixClient.type(m).equals("8")
            && RawFixClient.value(m, 150).equals("8") && RawFixClient.value(m, 11).equals(clOrdId)).count();
    }

    private static void awaitLine(final Path log, final String line) throws IOException {
        long deadline = System.nanoTime() + BIND_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (Files.exists(log) && Files.readString(log).contains(line)) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        }
        throw new AssertionError("no line \"" + line + "\" in " + log + " within " + BIND_TIMEOUT);
    }
}
