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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0092 (criterion 9) — an instrument migrates from one matching shard to another while orders
/// for it arrive at 200 a second, and no order is lost, no fill is duplicated, and each order's
/// reports arrive in order.
///
/// A Topology C venue with two matching shards (ADR 041, "Migration"): two Aeron Clusters, a
/// member of each on every host. AAPL trades on shard 0. Two clients send crossing limit orders
/// for it, a buy and a sell in turn, 200 orders a second. While they do, the operator asks the
/// coordinator to move AAPL to shard 1: the coordinator's `InstrumentMigrator` walks the ADR-028
/// phases in etcd, and the session process's migration agent copies the book to shard 1, has it
/// apply shard 0's commands for AAPL, then fences shard 0 and routes AAPL to shard 1. The flow goes
/// on through the move and after it.
///
/// From the FIX messages the clients received: every order is acknowledged and none rejected (no
/// lost orders); each trade report id appears exactly twice, once for each side, and the fills
/// after the move carry shard 1's id (no duplicate fills); each order's reports come new first and
/// with a cumulative quantity that never falls, in message sequence order (monotonic sequence).
@Tag("system")
class MigrationDuringTradingSystemTest {

    private static final Logger LOG = LoggerFactory.getLogger(MigrationDuringTradingSystemTest.class);

    private static final Duration DEPLOY_TIMEOUT = Duration.ofSeconds(240);
    private static final Duration FIX_LOGON_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration MIGRATION_TIMEOUT = Duration.ofSeconds(90);
    /// 200 orders a second: a buy or a sell every 5 ms.
    private static final long ORDER_INTERVAL_NANOS = Duration.ofMillis(5).toNanos();
    private static final Pattern PHASE = Pattern.compile("\"phase\"\\s*:\\s*\"([A-Z_]+)\"");
    private static final int FILL_SHARD_SHIFT = 59;

    private static final List<String> VENUE_PROCESSES = TopologyCSystemTest.VENUE_PROCESSES;

    private final Path workDir = Path.of("/tmp/migration-during-trading-orchestrated");
    private @Nullable MediaDriver mediaDriver;
    private @Nullable OrchestratorProcessFixture orchestrator;
    private final List<ArtioFixTestClient> clients = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        OrchestratedVenue.cleanWorkDir(workDir);
        mediaDriver = OrchestratedVenue.launchDriver("migration-during-trading");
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
    @DisplayName("an instrument migrates between shards at 200 orders a second losing and duplicating nothing")
    void anInstrumentMigratesBetweenShardsAt200OrdersASecondLosingAndDuplicatingNothing() throws Exception {
        MediaDriver driver = driver();
        int orderEntryPort = SharedPortAllocator.allocate();
        Path overlay = workDir.resolve("overlay.yml");
        Files.writeString(overlay, twoShardOverlay(orderEntryPort, driver.aeronDirectoryName()));
        OrchestratorProcessFixture fixture = OrchestratorProcessFixture.builder()
            .manifestTemplate(Path.of("src", "test", "resources", "orchestrator", "topology-c-two-shards.yaml"))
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
        OrchestratedVenue.awaitListening(orderEntryPort, FIX_LOGON_TIMEOUT);
        ArtioFixTestClient buyer = client(orderEntryPort, driver, "TESTOE1");
        ArtioFixTestClient seller = client(orderEntryPort, driver, "TESTOE2");
        assertThat(TopologyCSystemTest.roundTrip(buyer).getChar(FixTags.EXEC_TYPE)).isEqualTo('0');

        // The order flow, on its own thread, through the migration.
        List<String> sent = new ArrayList<>();
        AtomicBoolean flowing = new AtomicBoolean(true);
        Thread flow = new Thread(() -> {
            long next = System.nanoTime();
            int n = 0;
            while (flowing.get()) {
                boolean buy = n % 2 == 0;
                String clOrdId = "mig-" + (++n);
                (buy ? buyer : seller).send(ArtioNewOrderSingleBuilder.create()
                    .clOrdId(clOrdId).symbol("AAPL").side(buy ? '1' : '2').orderType('2').quantity("1")
                    .price("100").build());
                synchronized (sent) {
                    sent.add(clOrdId);
                }
                next += ORDER_INTERVAL_NANOS;
                LockSupport.parkNanos(Math.max(0, next - System.nanoTime()));
            }
        }, "migration-order-flow");
        flow.start();
        LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());

        // The operator moves AAPL to shard 1 while the flow goes on.
        long migrationStarted = System.nanoTime();
        String started = OrchestratedVenue.post(fixture.coordinatorBaseUrl() + "/coordinator/v1/migrations",
            "{\"instrumentId\":1,\"sourceShardId\":0,\"targetShardId\":1,\"reason\":\"OPERATOR\","
                + "\"operator\":\"system-test\"}", fixture.bearerToken());
        assertThat(started).contains("\"instrumentId\":1");
        String phase = awaitMigrationEnd(fixture);
        long migrationMillis = Duration.ofNanos(System.nanoTime() - migrationStarted).toMillis();
        int sentAtTheMove;
        synchronized (sent) {
            sentAtTheMove = sent.size();
        }
        assertThat(phase).as("the migration's last phase").isEqualTo("DONE");

        // More flow on the new shard, then the stragglers' reports.
        LockSupport.parkNanos(Duration.ofSeconds(5).toNanos());
        flowing.set(false);
        flow.join();
        LockSupport.parkNanos(Duration.ofSeconds(3).toNanos());

        List<String> orders;
        synchronized (sent) {
            orders = List.copyOf(sent);
        }
        Map<String, Character> outcome = new HashMap<>();
        Map<String, Integer> tradeReports = new HashMap<>();
        Map<String, List<FixView>> reportsByOrder = new HashMap<>();
        for (final ArtioFixTestClient client : List.of(buyer, seller)) {
            for (final FixView message : client.capturedMessages()) {
                if (!message.isSetField(FixTags.CL_ORD_ID) || !message.isSetField(FixTags.EXEC_TYPE)) {
                    continue;
                }
                String clOrdId = message.getString(FixTags.CL_ORD_ID);
                char execType = message.getChar(FixTags.EXEC_TYPE);
                outcome.putIfAbsent(clOrdId, execType);
                reportsByOrder.computeIfAbsent(clOrdId, id -> new ArrayList<>()).add(message);
                if (execType == 'F' && message.isSetField(FixTags.TRADE_REPORT_ID)) {
                    tradeReports.merge(message.getString(FixTags.TRADE_REPORT_ID), 1, Integer::sum);
                }
            }
        }
        long acknowledged = orders.stream().filter(id -> outcome.get(id) != null && outcome.get(id) == '0').count();
        List<String> rejected = orders.stream().filter(id -> outcome.get(id) != null && outcome.get(id) == '8')
            .toList();
        List<String> lost = orders.stream().filter(id -> !outcome.containsKey(id)).toList();
        List<String> duplicated = tradeReports.entrySet().stream().filter(e -> e.getValue() != 2)
            .map(Map.Entry::getKey).toList();
        long onTheNewShard = tradeReports.keySet().stream()
            .filter(id -> (tradeNumber(id) >>> FILL_SHARD_SHIFT & 0xF) == 1).count();
        List<String> outOfOrder = orders.stream().filter(id -> !inOrder(reportsByOrder.get(id))).toList();
        LOG.info("Migration during trading: {} orders sent ({} by the end of the move, {} ms), {} acknowledged, "
            + "{} rejected, {} lost; {} trades, {} on shard 1; {} out of order", orders.size(), sentAtTheMove,
            migrationMillis, acknowledged, rejected.size(), lost.size(), tradeReports.size(), onTheNewShard,
            outOfOrder.size());

        assertThat(lost).as("orders never acknowledged (lost)").isEmpty();
        assertThat(rejected).as("orders rejected during the migration").isEmpty();
        assertThat(acknowledged).isEqualTo(orders.size());
        assertThat(duplicated).as("trade reports not seen exactly once on each side (duplicated fills)").isEmpty();
        assertThat(tradeReports).as("trades").hasSizeGreaterThanOrEqualTo(orders.size() / 2 - 1);
        assertThat(onTheNewShard).as("trades made on shard 1 after the move").isPositive();
        assertThat(outOfOrder).as("orders whose reports came out of order").isEmpty();
    }

    /// An order's reports, in the order received: new first, then a cumulative quantity that never
    /// falls.
    private static boolean inOrder(final @Nullable List<FixView> reports) {
        if (reports == null || reports.isEmpty() || reports.get(0).getChar(FixTags.EXEC_TYPE) != '0') {
            return false;
        }
        double cumulative = 0;
        for (final FixView report : reports) {
            if (report.isSetField(FixTags.CUM_QTY)) {
                double next = report.getDouble(FixTags.CUM_QTY);
                if (next < cumulative) {
                    return false;
                }
                cumulative = next;
            }
        }
        return true;
    }

    /// Waits for the migration of AAPL to end, and returns its last phase (`DONE` or `ABORTED`).
    private static String awaitMigrationEnd(final OrchestratorProcessFixture fixture) {
        long deadline = System.nanoTime() + MIGRATION_TIMEOUT.toNanos();
        String last = "";
        while (System.nanoTime() < deadline) {
            String status = OrchestratedVenue.get(fixture.coordinatorBaseUrl() + "/coordinator/v1/migrations/1",
                fixture.bearerToken());
            Matcher matcher = PHASE.matcher(status);
            if (matcher.find()) {
                String phase = matcher.group(1);
                if (!phase.equals(last)) {
                    LOG.info("Migration of AAPL: {}", status);
                    last = phase;
                }
                if (phase.equals("DONE") || phase.equals("ABORTED")) {
                    return phase;
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
        }
        throw new IllegalStateException("the migration did not end within " + MIGRATION_TIMEOUT + "; last phase "
            + last);
    }

    /// The orchestrated venue's overlay, with a second instrument on shard 1 (so that both shards
    /// trade) and AAPL on shard 0.
    private static String twoShardOverlay(final int orderEntryPort, final String aeronDirectory) {
        String overlay = OrchestratedVenue.overlay(orderEntryPort, SharedPortAllocator.allocate(), aeronDirectory);
        String aapl = "      shard: 0\n";
        int at = overlay.indexOf(aapl);
        if (at < 0) {
            throw new IllegalStateException("the overlay has no instrument on shard 0");
        }
        return overlay.substring(0, at + aapl.length())
            + "    - id: 2\n"
            + "      symbol: MSFT\n"
            + "      tick: \"0.0001\"\n"
            + "      lowest-price: \"0.0001\"\n"
            + "      highest-price: \"100\"\n"
            + "      min-qty: 1\n"
            + "      max-qty: 1000000\n"
            + "      lot-size: 1\n"
            + "      shard: 1\n"
            + overlay.substring(at + aapl.length());
    }

    private ArtioFixTestClient client(final int orderEntryPort, final MediaDriver driver, final String compId) {
        ArtioFixTestClient client = new ArtioFixTestClient("localhost", orderEntryPort, compId, "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS, driver.aeronDirectoryName());
        clients.add(client);
        client.libraryStreamIds(13, 14); // the session engine's library streams
        client.start();
        client.awaitLogon(FIX_LOGON_TIMEOUT);
        return client;
    }

    private MediaDriver driver() {
        MediaDriver driver = mediaDriver;
        if (driver == null) {
            throw new IllegalStateException("no media driver");
        }
        return driver;
    }

    /// T-0511: a trade's 64-bit number from its id's text. On a cluster the text is 22 characters of
    /// the URL-safe alphabet, the log incarnation (11) and then the number (11); elsewhere it is the
    /// number's decimal. A participant treats the text as opaque: only this test looks inside it, for
    /// the shard that made the trade.
    private static long tradeNumber(final String tradeId) {
        if (tradeId.length() != com.soliscode.market.api.VenueIds.TRADE_ID_LENGTH) {
            return Long.parseLong(tradeId);
        }
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        long number = 0L;
        for (int at = 11; at < tradeId.length(); at++) {
            number = number << 6 | alphabet.indexOf(tradeId.charAt(at));
        }
        return number;
    }
}
