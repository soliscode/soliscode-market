/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf.multijvm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.BootJars;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTestClient;

/// Abstract base for T-0096 multi-JVM Topology B perf ITs. Lifts the
/// 3-JVM spawning logic from `TopologyBMultiProcessSystemTest` (T-0091's
/// smoke harness) into a reusable per-class fixture: matching-primary +
/// admin-active + session-active JVMs share a Chronicle Queue directory
/// for both the matching command/event channel and the admin broadcast
/// channel. Tests in this hierarchy connect a single `FixTestClient` to
/// the session-active JVM's order-entry FIX acceptor and measure
/// round-trip latency through the cross-process matching channel.
///
/// Lifecycle: `@BeforeAll` spawns the three JVMs once per test class so
/// the 15–30 s boot cost is amortised across many test methods. Each
/// `@BeforeEach` calls `clearCaptured()` on the FIX client. `@AfterAll`
/// stops the FIX client and SIGTERMs the three JVMs (with a SIGKILL
/// grace window).
///
/// Topology B vs single-JVM:
///
///   - **matching-primary JVM** owns the matching engine, sequencer,
///     order book, stop list, and writes events into the Chronicle
///     Queue events channel.
///   - **session-active JVM** owns the FIX acceptor, session translator,
///     and writes commands into the Chronicle Queue commands channel.
///   - **admin-active JVM** owns the admin broadcast channel and
///     publishes `MARKET_STATE_OPEN` at boot via `TradingScheduler`'s
///     `publish-market-open-on-start` flag.
///
/// The order-entry hot path therefore traverses two real cross-process
/// hops (session → matching, matching → session), exercising SBE encode,
/// Chronicle Queue append + fsync, Chronicle Queue tail-poll, and
/// matching-side decode — none of which run in T-0079's single-JVM
/// scaffold.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class TopologyBMultiJvmPerfBase {

    private static final Logger LOG = LoggerFactory.getLogger(TopologyBMultiJvmPerfBase.class);

    private static final Duration BOOT_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration BOOT_POLL = Duration.ofMillis(200);
    private static final Duration FIX_LOGON_TIMEOUT = Duration.ofSeconds(20);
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

    /// Order-entry FIX client connected to the session-active JVM. Shared
    /// across all test methods in the class. Note: T-0096 (v1) does **not**
    /// connect a market-data client because the MD FIX acceptor lives in
    /// the `market-data-primary` role (a separate JVM that this harness
    /// does not yet spawn). The order-entry hot-path measurement does not
    /// depend on MD subscriber activity for its dominant cost — the §9
    /// doc records the absence of back-pressure from a real MD consumer
    /// as a caveat. Adding a 4th JVM for MD is a follow-up.
    protected @Nullable FixTestClient orderEntryClient;

    /// Stable working directory per test class (under `/tmp/`). Not
    /// `@TempDir` so post-mortem log inspection is easy on failure.
    private final Path workDir;

    private @Nullable Path overlayPath;
    private @Nullable Path matchingChronicleDir;
    private @Nullable Path adminChronicleDir;
    private int orderEntryPort = -1;
    private int marketDataPort = -1;

    private @Nullable SpawnedProcess matchingProc;
    private @Nullable SpawnedProcess adminProc;
    private @Nullable SpawnedProcess sessionProc;

    protected TopologyBMultiJvmPerfBase() {
        this.workDir = Path.of("/tmp", "market-perf-multijvm-" + this.getClass().getSimpleName());
    }

    /// CompID for the test's FIX client (sender). Override to keep
    /// QFJ session-registry entries disjoint when multiple multi-JVM
    /// perf ITs run in the same Maven fork.
    protected String senderCompId() {
        return "MJSEND";
    }

    /// Acceptor CompID. Must match the YAML overlay's
    /// `market.sessions.acceptor-comp-id`.
    protected String acceptorCompId() {
        return "MJMARKET";
    }

    @BeforeAll
    void spawnTopology() throws Exception {
        // Clean / recreate the work dir so a previous failed run does not
        // leave stale Chronicle Queue files behind.
        if (Files.exists(workDir)) {
            try (var paths = Files.walk(workDir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (final IOException ignored) {
                        // best-effort cleanup
                    }
                });
            }
        }
        Files.createDirectories(workDir);

        Path marketAppJar = locateMarketAppBootJar();
        orderEntryPort = SharedPortAllocator.allocate();
        marketDataPort = SharedPortAllocator.allocate();
        matchingChronicleDir = workDir.resolve("matching");
        adminChronicleDir = workDir.resolve("admin");
        overlayPath = workDir.resolve("overlay.yml");
        writeOverlay();

        long bootStart = System.nanoTime();

        // Spawn order: matching first (consumer end of commands queue),
        // then admin (so its MARKET_STATE_OPEN broadcast is ready by the
        // time the session JVM attaches its tailer), then session.
        matchingProc = spawnRole(marketAppJar, "matching-primary");
        waitForBoot(matchingProc, "matching-primary");

        adminProc = spawnRole(marketAppJar, "admin-active");
        waitForBoot(adminProc, "admin-active");

        sessionProc = spawnRole(marketAppJar, "session-active");
        waitForBoot(sessionProc, "session-active");

        long bootElapsedMs = (System.nanoTime() - bootStart) / 1_000_000L;
        LOG.info("PERF multi-JVM boot complete elapsed_ms={} class={}",
            bootElapsedMs, this.getClass().getSimpleName());

        orderEntryClient = new FixTestClient(
            "localhost", orderEntryPort, senderCompId(), acceptorCompId());
        orderEntryClient.start();
        orderEntryClient.awaitLogon(FIX_LOGON_TIMEOUT);
    }

    @AfterAll
    void teardownTopology() {
        if (orderEntryClient != null) {
            try {
                orderEntryClient.stop();
            } catch (final Exception ignored) {
                // best-effort
            }
        }
        stopProcess(sessionProc);
        stopProcess(matchingProc);
        stopProcess(adminProc);
    }

    @BeforeEach
    void clearClientCapture() {
        if (orderEntryClient != null) {
            orderEntryClient.clearCaptured();
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static Path locateMarketAppBootJar() {
        String prop = System.getProperty("market.app.boot.jar");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop);
        }
        Path candidate = BootJars.in(Path.of("..", "market-app", "target"), "market-app");
        if (!Files.exists(candidate)) {
            throw new IllegalStateException(
                "market-app-*-boot.jar not found at " + candidate
                + " — run `mvn -pl market-app -am install -Djacoco.check.skip=true -DskipTests` "
                + "from the repo root first.");
        }
        return candidate;
    }

    private void writeOverlay() throws IOException {
        // Note: the overlay tracks the YAML in TopologyBMultiProcessSystemTest
        // (T-0091's smoke). Persistence is OFF — matching commands cross JVMs
        // via the Chronicle Queue *matching-channel* (`market.transport.matching-channel`),
        // not via the command/event-log persistence stack. T-0096 measures the
        // IPC delta; persistence is an additive cost left to a future task.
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
                - name: "Perf Firm"
                  id: 1
                  smp-enabled: false
                  sessions:
                    - target-comp-id: %SENDER%
                      heartbeat-interval: 30
                      cancel-on-disconnect: false
                      allowed-instruments: "*"
              sessions:
                acceptor-comp-id: %ACCEPTOR%
                heartbeat-policy: SERVER_WINS
                seq-num-reset-policy: CONTINUE
                double-logon-policy: FORCE_LOGOUT_OLD
                min-heartbeat-interval: 5
                max-auth-failures: 5
                auth-failure-window-seconds: 60
                auth-lockout-seconds: 300
                list:
                  - target-comp-id: %MD_SENDER%
                    heartbeat-interval: 30
                    cancel-on-disconnect: false
                    session-type: MARKET_DATA
              session:
                store-type: MEMORY
                reference-price: { store-type: NONE }
              features:
                order-types: [LIMIT]
                time-in-force: [DAY]
                sides: [BUY, SELL]
                peg-types: []
                exec-inst: []
                mass-operations: [MASS_CANCEL, MASS_STATUS]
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
                  tick: "1"
                  lowest-price: "0.0001"
                  highest-price: "1000"
                  min-qty: 1
                  max-qty: 1000000
                  lot-size: 1
                  shard: 0
              pre-trade:
                max-resting-orders: 512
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
            .replace("%SENDER%", senderCompId())
            .replace("%ACCEPTOR%", acceptorCompId())
            .replace("%MD_SENDER%", "MD" + senderCompId());
        Files.writeString(overlayPath, yaml);
    }

    private SpawnedProcess spawnRole(final Path marketAppJar, final String roleProfile) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExecutable());
        cmd.addAll(JVM_FLAGS);
        cmd.add("-Dmarket.topology=ROLE_DRIVEN");
        // T-0072 / T-0079 leave the latency-tap system property exported into the
        // spawned JVM so it is honoured if the run sets it; per-process taps still
        // need cross-process aggregation to be useful — see T-0096 acceptance #4.
        String taps = System.getProperty("market.perf.latency-taps");
        if (taps != null) {
            cmd.add("-Dmarket.perf.latency-taps=" + taps);
        }
        cmd.add("-jar");
        cmd.add(marketAppJar.toString());
        cmd.add("--spring.config.additional-location=file:" + overlayPath);
        cmd.add("--spring.profiles.active=" + roleProfile);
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

    private static void stopProcess(final @Nullable SpawnedProcess p) {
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
