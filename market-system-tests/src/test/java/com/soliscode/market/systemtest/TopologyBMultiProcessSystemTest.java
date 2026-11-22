/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.BootJars;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

import static com.soliscode.market.test.assertion.MarketAssertions.assertThat;

/// T-0091's smoke: prove the Phase B+C per-role JVM decomposition works
/// end-to-end at the application layer. Spawns three real subprocess
/// JVMs sharing two Chronicle Queue transports:
///
/// ```
///                  /transport/matching/   (B-3)
///   matching-primary ◄─────────────► session-active ◄── FIX client
///                                      ▲
///                                      │ /transport/admin/   (C-6)
///   admin-active ─── publishes ────────┘
///   (publishes MARKET_STATE_OPEN at boot via the C-7 bootstrap flag)
/// ```
///
/// The order travels: FIX client → session JVM → matching channel (Chronicle) →
/// matching JVM → reverse path → FIX client. The market opens because admin-active
/// publishes `MARKET_STATE_OPEN` at boot via the admin broadcast channel
/// (Chronicle), session-active's `MarketStateAdminBroadcastConsumer` applies it
/// to `MarketStateManager.open()`, then FIX logons + orders are accepted.
///
/// T-0131 — FIX client migrated to Artio. The test-JVM owns the Aeron
/// `MediaDriver` and passes its directory to the spawned `session-active` JVM
/// via `--market.artio.external-driver=true
/// --market.artio.aeron-directory=...`. The session-active JVM's Artio engine
/// binds to that shared driver, and the `ArtioFixTestClient` in the test JVM
/// joins the same driver so the test-side FixLibrary can acquire the session
/// over Aeron IPC across the JVM boundary.
@Tag("system")
class TopologyBMultiProcessSystemTest {

    private static final Logger LOG =
            LoggerFactory.getLogger(TopologyBMultiProcessSystemTest.class);

    private static final Duration BOOT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration BOOT_POLL = Duration.ofMillis(200);
    private static final Duration FIX_LOGON_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration EXEC_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration SIGTERM_GRACE = Duration.ofSeconds(8);

    private static final List<String> JVM_FLAGS = List.of(
        "--enable-preview",
        "--sun-misc-unsafe-memory-access=allow",
        "-XX:+EnableDynamicAgentLoading",
        "-Xshare:off",
        "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
        "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
        "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
        "--add-opens", "java.base/java.lang=ALL-UNNAMED");

    /// **Stable** working directory under `/tmp/topology-b-multi-process` (not
    /// `@TempDir`) so the per-role logs survive a failure for post-mortem.
    /// Each run wipes and re-creates.
    Path workDir = Path.of("/tmp/topology-b-multi-process");

    private Path marketAppJar;
    private Path overlayPath;
    private Path matchingChronicleDir;
    private Path adminChronicleDir;
    private int orderEntryPort;
    private int marketDataPort;
    private SpawnedProcess matchingProc;
    private SpawnedProcess sessionProc;
    private SpawnedProcess adminProc;
    private MediaDriver mediaDriver;
    private ArtioFixTestClient fixClient;

    @BeforeEach
    void resolveJarAndPorts() throws IOException {
        // Clean and recreate the stable work dir.
        if (Files.exists(workDir)) {
            try (var paths = Files.walk(workDir)) {
                paths.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (final IOException ignored) {
                            // best-effort cleanup
                        }
                    });
            }
        }
        Files.createDirectories(workDir);

        marketAppJar = locateMarketAppBootJar();
        orderEntryPort = SharedPortAllocator.allocate();
        marketDataPort = SharedPortAllocator.allocate();
        matchingChronicleDir = workDir.resolve("matching");
        adminChronicleDir = workDir.resolve("admin");
        overlayPath = workDir.resolve("overlay.yml");

        // T-0131: launch the Aeron MediaDriver in the test JVM with a
        // unique directory and SHARED threading mode (single conductor
        // thread is plenty for one test session). Both the test client
        // and the spawned session JVM connect to this driver via the
        // `aeron-directory` path — Aeron IPC works across processes when
        // they share the driver directory.
        Path aeronDir = Path.of("/tmp", "aeron-topology-b-mp-" + UUID.randomUUID());
        mediaDriver = MediaDriver.launchEmbedded(
            new MediaDriver.Context()
                .aeronDirectoryName(aeronDir.toString())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnStart(true)
                .dirDeleteOnShutdown(true));
    }

    @AfterEach
    void teardown() {
        if (fixClient != null) {
            try { fixClient.stop(); } catch (final Exception ignored) { /* best effort */ }
        }
        stopProcess(sessionProc);
        stopProcess(matchingProc);
        stopProcess(adminProc);
        if (mediaDriver != null) {
            try { mediaDriver.close(); } catch (final Exception ignored) { /* best effort */ }
        }
    }

    @Test
    @DisplayName("new order round trips through chronicle queue in three jvm topology")
    void newOrderRoundTripsThroughChronicleQueueInThreeJvmTopology() throws Exception {
        writeOverlay();

        // Spawn order: matching first (it's the consumer end of the commands queue),
        // then admin (so its MARKET_STATE_OPEN broadcast is ready by the time session
        // attaches its tailer), then session.
        matchingProc = spawnRole("matching-primary");
        waitForBoot(matchingProc, "matching-primary");

        adminProc = spawnRole("admin-active");
        waitForBoot(adminProc, "admin-active");

        sessionProc = spawnRole("session-active");
        waitForBoot(sessionProc, "session-active");

        // Session's admin-broadcast consumer is now polling. Admin-active's
        // TradingScheduler published MARKET_STATE_OPEN at its `start()`. The
        // consumer should apply it within a few hundred ms — but we don't
        // probe `MarketStateManager` directly (it's in another JVM). Instead
        // we let `awaitLogon` do the waiting: FIX logon only succeeds after
        // the market gate is open.
        fixClient = new ArtioFixTestClient(
            "localhost", orderEntryPort, "TESTOE1", "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
            mediaDriver.aeronDirectoryName());
        fixClient.libraryStreamIds(13, 14);
        fixClient.start();
        fixClient.awaitLogon(FIX_LOGON_TIMEOUT);

        // Order travels:
        //   FIX client → session JVM → matching ChronicleQueueTransport.send()
        //     → on-disk commands queue
        //     → matching JVM ChronicleQueueTransportMatchingSide.poll()
        //     → matching engine processes
        //     → matching JVM ChronicleQueueTransportMatchingSide.send(event)
        //     → on-disk events queue
        //     → session JVM ChronicleQueueTransport.poll()
        //     → session translates to ExecutionReport
        //     → FIX client receives
        // T-0123 accommodation: the venue has a documented per-logon window
        // (~100 ms under load) between FIX logon-ack and Artio library
        // acquisition in which an inbound business message is dropped and —
        // without an inbound archive — unrecoverable (see #155 forensics,
        // #123 for the fix). This test's subject is the 3-JVM round-trip
        // plumbing, not first-message-loss, so one resend with a fresh
        // ClOrdID is permitted, loudly logged. Two consecutive losses are
        // a real failure.
        FixView exec = null;
        RuntimeException lastTimeout = null;
        for (int attempt = 1; attempt <= 2 && exec == null; attempt++) {
            String clOrdId = "ord-" + System.nanoTime();
            fixClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol("AAPL")
                .side('1')
                .orderType('2')
                .quantity("100")
                .price("100")
                .build());
            try {
                exec = fixClient.awaitExecReport(clOrdId, EXEC_TIMEOUT);
            } catch (final RuntimeException e) {
                lastTimeout = e;
                LOG.warn("TBMP attempt {} lost its NOS (documented T-0123 "
                        + "logon-acquisition window) — {}", attempt, e.toString());
            }
        }
        if (exec == null) {
            archiveChildLogs();
            throw lastTimeout != null ? lastTimeout : new IllegalStateException("no ER");
        }
        assertThat(exec).isNew();
    }

    /// T-0242 (F-004 Rule TIF-2, ADR-040 rule 2.3) — a good-till-date order due before the next
    /// open expires when its instrument closes, in a deployment where the trading scheduler
    /// (`admin-active`) and the session layer (`session-active`) are separate processes.
    ///
    /// The order is good till today and rests. The scheduler's process is then stopped and
    /// started again with its clock at 18:00, after the close: at start it reconciles the
    /// instrument to its schedule, the matching process closes the instrument, and the session
    /// process, on that `PHASE_CHANGE`, expires the order. Before T-0242 the expiry was a call
    /// from the scheduler to a monitor that does not exist in its process, and nothing happened.
    @Test
    @DisplayName("a good till date order expires at the close when the scheduler runs in another process")
    void aGoodTillDateOrderExpiresAtTheCloseWhenTheSchedulerRunsInAnotherProcess() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                com.soliscode.market.test.time.VenueTestClock.isInstalled(),
                "needs the fixed test clock (it starts on 2026-01-05)");
        writeOverlay();
        matchingProc = spawnRole("matching-primary");
        waitForBoot(matchingProc, "matching-primary");
        adminProc = spawnRole("admin-active");
        waitForBoot(adminProc, "admin-active");
        sessionProc = spawnRole("session-active");
        waitForBoot(sessionProc, "session-active");
        fixClient = new ArtioFixTestClient(
            "localhost", orderEntryPort, "TESTOE1", "TESTMARKET",
            ArtioFixTestClient.DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
            mediaDriver.aeronDirectoryName());
        fixClient.libraryStreamIds(13, 14);
        fixClient.start();
        fixClient.awaitLogon(FIX_LOGON_TIMEOUT);

        // The order, good till today. One resend is allowed for the T-0123 logon window, as in
        // the round-trip test above.
        String gtdId = null;
        RuntimeException lastTimeout = null;
        for (int attempt = 1; attempt <= 2 && gtdId == null; attempt++) {
            String clOrdId = "gtd-" + System.nanoTime();
            fixClient.send(ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId).symbol("AAPL").side('1').orderType('2').timeInForce('6')
                .expireDate("20260105").quantity("100").price("100").build());
            try {
                assertThat(fixClient.awaitExecReport(clOrdId, EXEC_TIMEOUT)).isNew();
                gtdId = clOrdId;
            } catch (final RuntimeException e) {
                lastTimeout = e;
                LOG.warn("TBMP attempt {} lost its NOS (documented T-0123 "
                        + "logon-acquisition window) — {}", attempt, e.toString());
            }
        }
        if (gtdId == null) {
            archiveChildLogs();
            throw lastTimeout != null ? lastTimeout : new IllegalStateException("no ER");
        }

        // The scheduler's process comes back after the close.
        stopProcess(adminProc);
        adminProc = spawnRole("admin-active", "--market.clock.start=2026-01-05T18:00:00Z");

        try {
            FixView expired = fixClient.awaitExecReportWithType(gtdId, 'C', BOOT_TIMEOUT.plus(EXEC_TIMEOUT));
            char ordStatus = expired.getChar(com.soliscode.market.test.fix.FixTags.ORD_STATUS);
            org.assertj.core.api.Assertions.assertThat(ordStatus).as("OrdStatus").isEqualTo('C');
        } catch (final RuntimeException e) {
            archiveChildLogs();
            throw e;
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /// T-0155 diagnostics: on ER-timeout, snapshot the child-JVM logs to a
    /// timestamped directory before teardown overwrites them on rerun.
    private void archiveChildLogs() {
        try {
            Path dest = Path.of("/tmp/tbmp-fail-" + System.currentTimeMillis());
            Files.createDirectories(dest);
            try (var paths = Files.list(workDir)) {
                for (final Path f : paths.filter(Files::isRegularFile).toList()) {
                    Files.copy(f, dest.resolve(f.getFileName()));
                }
            }
            LOG.warn("TBMP failure logs archived to {}", dest);
        } catch (final IOException e) {
            LOG.warn("TBMP failure-log archive failed: {}", e.toString());
        }
    }

    private static Path locateMarketAppBootJar() {
        String prop = System.getProperty("market.app.boot.jar");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop);
        }
        Path candidate = BootJars.in(Path.of("..", "market-app", "target"), "market-app");
        if (!Files.exists(candidate)) {
            throw new IllegalStateException(
                "market-app-*-boot.jar not found at " + candidate
                + " — run `mvn install -Djacoco.check.skip=true -DskipTests` "
                + "from the repo root first (see CLAUDE.md memory).");
        }
        return candidate;
    }

    private void writeOverlay() throws IOException {
        String yaml = """
            market:
              config: { source: YAML }
              transport:
                type: IN_PROCESS
                inbound-queue-capacity: 4096
                outbound-queue-capacity: 4096
                matching-channel:
                  type: CHRONICLE
                  chronicle-path: %MATCHING_CHRONICLE%
              admin:
                enabled: false
                broadcast-channel:
                  type: CHRONICLE
                  chronicle-path: %ADMIN_CHRONICLE%
              trading-schedule:
                timezone: UTC
              trading-scheduler:
                publish-market-open-on-start: true
              matching:
                thread-count: 1
                order-state-pool-size: 1024
                max-price-levels-per-instrument: 500
                stop-cascade-depth-limit: 8
                stop-trigger-mode: DEFERRED
                stop-trigger-batch-size: 10
              order-entry: { port: %OE_PORT% }
              market-data: { port: %MD_PORT%, depth: 5, io-threads: 1 }
              lease: { type: IN_MEMORY, ttl-seconds: 10, heartbeat-interval-seconds: 3 }
              persistence: { enabled: false }
              metrics: { enabled: false }
              rate-limit: { enabled: false }
              drop-copy: { enabled: false }
              rfq: { enabled: false }
              testing: { reset-enabled: false }
              quiescence: { min-quiet-seconds: 1 }
              # T-0131: point the spawned session JVM's Artio engine at
              # the test-JVM-owned MediaDriver. The test's ArtioFixTestClient
              # connects to the same driver, so the test-side library can
              # acquire the venue's Artio session over Aeron IPC across
              # the JVM boundary.
              artio:
                external-driver: true
                aeron-directory: %AERON_DIR%
                # `ArtioInfrastructureConfiguration` creates an MD Artio
                # engine bound to `market.market-data.port` when this is
                # true (the default). All three role JVMs in this test
                # share the same overlay → all three would race the same
                # port and only one would win. Disable the MD engine — the
                # OE session-layer Artio engine on `session-active` lives
                # under `SessionArtioLibraryConfiguration` (`@Profile`) and
                # is unaffected.
                market-data:
                  enabled: false
              # `application.yml` defaults `market.md-fix.enabled=true` so
              # `MdFixConfiguration` tries to wire `mdFixAcceptorBridge`,
              # which depends on `DepthCacheStore` — a bean defined on
              # `MarketDataPrimaryConfiguration` (profile=`topology-b-primary`).
              # The role-driven matching-primary / admin-active JVMs do not
              # carry that profile, so the dependency can't be satisfied and
              # the context fails to refresh. Disable MD-FIX here — this
              # test doesn't exercise market data, only order-entry round-trip.
              md-fix:
                enabled: false
              risk:
                max-net-long-position: 1000000
                max-net-short-position: 1000000
                max-gross-position: 2000000
                max-daily-qty: 1000000
                max-daily-notional: 10000000000000
                max-open-exposure: 10000000000000
                max-firm-open-exposure: 10000000000000
                max-order-notional: 10000000000000
              firms:
                - name: "Test Firm"
                  id: 1
                  smp-enabled: false
                  sessions:
                    - target-comp-id: TESTOE1
                      heartbeat-interval: 30
                      cancel-on-disconnect: false
                      allowed-instruments: "*"
              sessions:
                acceptor-comp-id: TESTMARKET
                heartbeat-policy: SERVER_WINS
                seq-num-reset-policy: CONTINUE
                double-logon-policy: FORCE_LOGOUT_OLD
                min-heartbeat-interval: 5
                max-auth-failures: 5
                auth-failure-window-seconds: 60
                auth-lockout-seconds: 300
                list:
                  - target-comp-id: TESTMD1
                    heartbeat-interval: 30
                    cancel-on-disconnect: false
                    session-type: MARKET_DATA
              session:
                store-type: MEMORY
                reference-price: { store-type: NONE }
              features:
                order-types: [LIMIT]
                time-in-force: [DAY, GTD]
                sides: [BUY, SELL]
                peg-types: []
                exec-inst: []
                mass-operations: []
                quote-management: []
                cross-and-multileg: []
                post-trade: []
                market-data: [SNAPSHOT]
                pre-trade: []
                session-layer: []
                auxiliary-channels: []
              instruments:
                - id: 1
                  symbol: AAPL
                  tick: "0.0001"
                  lowest-price: "0.0001"
                  highest-price: "100"
                  min-qty: 1
                  max-qty: 1000000
                  lot-size: 1
                  shard: 0
            spring:
              autoconfigure:
                exclude:
                  - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
                  - org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration
              main:
                web-application-type: none
                keep-alive: true
            """
            .replace("%MATCHING_CHRONICLE%", matchingChronicleDir.toAbsolutePath().toString())
            .replace("%ADMIN_CHRONICLE%", adminChronicleDir.toAbsolutePath().toString())
            .replace("%OE_PORT%", String.valueOf(orderEntryPort))
            .replace("%MD_PORT%", String.valueOf(marketDataPort))
            .replace("%AERON_DIR%", mediaDriver.aeronDirectoryName());
        Files.writeString(overlayPath, yaml);
    }

    private SpawnedProcess spawnRole(final String roleProfile, final String... moreArgs) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExecutable());
        cmd.addAll(JVM_FLAGS);
        // T-0218: every role reads this JVM's test clock.
        cmd.addAll(com.soliscode.market.test.time.VenueTestClock.jvmArgs());
        cmd.add("-Dmarket.topology=ROLE_DRIVEN");
        cmd.add("-jar");
        cmd.add(marketAppJar.toString());
        cmd.add("--spring.config.additional-location=file:" + overlayPath);
        cmd.add("--spring.profiles.active=" + roleProfile);
        cmd.addAll(List.of(moreArgs));
        Path logFile = workDir.resolve(roleProfile + ".log");
        Files.write(logFile,
            ("=== launch: " + String.join(" ", cmd) + "\n").getBytes(),
            StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        Process p = new ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()))
            .start();
        return new SpawnedProcess(roleProfile, p, logFile);
    }

    private static String javaExecutable() {
        String javaHome = System.getProperty("java.home");
        Path candidate = Path.of(javaHome, "bin", "java");
        return Files.isExecutable(candidate) ? candidate.toString() : "java";
    }

    private static void waitForBoot(final SpawnedProcess p, final String label) throws Exception {
        long deadline = System.nanoTime() + BOOT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (!p.process.isAlive()) {
                throw new AssertionError(
                    label + " JVM exited before boot completed; log " + p.logFile + "\n"
                    + "Last lines:\n" + tail(p.logFile, 40));
            }
            if (Files.exists(p.logFile)) {
                String content = Files.readString(p.logFile);
                if (content.contains("Started MarketApplication")) {
                    return;
                }
                if (content.contains("APPLICATION FAILED TO START")) {
                    throw new AssertionError(
                        label + " JVM reported APPLICATION FAILED TO START; log " + p.logFile + "\n"
                        + "Last lines:\n" + tail(p.logFile, 60));
                }
            }
            LockSupport.parkNanos(BOOT_POLL.toNanos());
        }
        throw new AssertionError(
            label + " JVM did not report boot within " + BOOT_TIMEOUT + "; log " + p.logFile + "\n"
            + "Last lines:\n" + tail(p.logFile, 60));
    }

    private static String tail(final Path file, final int lines) {
        try {
            List<String> all = Files.readAllLines(file);
            int from = Math.max(0, all.size() - lines);
            return String.join("\n", all.subList(from, all.size()));
        } catch (final IOException e) {
            return "(could not read log: " + e.getMessage() + ")";
        }
    }

    private static void stopProcess(final SpawnedProcess p) {
        if (p == null || !p.process.isAlive()) {
            return;
        }
        p.process.destroy();
        try {
            if (!p.process.waitFor(SIGTERM_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                p.process.destroyForcibly();
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            p.process.destroyForcibly();
        }
    }

    private record SpawnedProcess(String label, Process process, Path logFile) {}
}
