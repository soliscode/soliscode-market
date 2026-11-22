/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

import java.io.IOException;
import java.io.PrintWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.soliscode.market.app.MarketApplication;
import com.soliscode.market.app.config.TestResetService;
import com.soliscode.market.session.MarketStateManager;
import com.soliscode.market.session.artiogen.builder.NewOrderSingleEncoder;
import com.soliscode.market.test.SharedPortAllocator;
import com.soliscode.market.test.fix.FixTestClient;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;

/// Standalone characterization harness for the market order-entry + matching path.
///
/// Runs three scenarios at configurable rate and duration, collects round-trip
/// latency histograms, and writes structured JSON or CSV output for offline
/// comparison across configurations and hardware.
///
/// Scenarios:
///   1. single-session/single-instrument — baseline latency and throughput
///   2. multi-session/single-instrument  — concurrency overhead (only when sessions > 1)
///   3. single-session/multi-instrument  — per-instrument dispatch overhead (only when instruments > 1)
///
/// System properties (all optional):
///   benchmark.ops          target orders-per-second        (default: 500)
///   benchmark.warmup       warmup duration in seconds      (default: 10)
///   benchmark.duration     measurement duration in seconds (default: 30)
///   benchmark.instruments  number of instruments (1–5)     (default: 1)
///   benchmark.sessions     number of sessions (1–4)        (default: 1)
///   benchmark.format       "json" or "csv"                 (default: json)
///   benchmark.output       output file path                (default: benchmark-results.json)
///
/// Run:
///   mvn -pl market-perf-tests compile exec:exec \
///       -Dbenchmark.ops=1000 -Dbenchmark.duration=60
public final class BenchmarkMain {

    static final String[] SYMBOLS    = {"AAPL", "MSFT", "GOOG", "AMZN", "TSLA"};
    static final String[] CLIENT_IDS = {"BMCLIENT1", "BMCLIENT2", "BMCLIENT3", "BMCLIENT4"};
    static final String   ACCEPTOR   = "BMMARKET";

    private static final Logger LOG = LoggerFactory.getLogger(BenchmarkMain.class);

    private BenchmarkMain() {
        // utility class; entry point is main
    }

    /// Boots the market under the topology-a benchmark profile, runs the
    /// configured scenarios, and writes the latency results to the output file.
    ///
    /// @param args ignored; configuration is read from system properties
    /// @throws Exception if startup, the benchmark run, or result writing fails
    public static void main(final String[] args) throws Exception {
        BenchmarkConfig config = BenchmarkConfig.fromSystemProperties();
        validateConfig(config);
        LOG.info("Benchmark config: ops={} warmup={}s duration={}s instruments={} sessions={} format={}",
                config.ordersPerSecond(), config.warmupSeconds(), config.measurementSeconds(),
                config.instrumentCount(), config.sessionCount(), config.outputFormat());

        int oePort = SharedPortAllocator.allocate();
        int mdPort = SharedPortAllocator.allocate();
        LOG.info("Allocated ports: oe={} md={}", oePort, mdPort);

        // topology-a activates TopologyAConfiguration (Transport + matching beans);
        // benchmark overrides instruments/sessions from application-benchmark.yml.
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(MarketApplication.class)
                .run("--spring.profiles.active=topology-a,benchmark",
                     "--market.order-entry.port=" + oePort,
                     "--market.market-data.port=" + mdPort);

        ctx.getBean(MarketStateManager.class).open();
        LOG.info("Market state opened");

        FixTestClient[] clients = createClients(config, oePort);
        TestResetService resetService = ctx.getBean(TestResetService.class);

        try {
            List<ScenarioResult> results = new ArrayList<>();

            // Scenario 1: single-session / single-instrument (always)
            results.add(runScenario("single-session/single-instrument", config,
                    new FixTestClient[]{clients[0]},
                    new String[]{SYMBOLS[0]},
                    resetService));

            // Scenario 2: multi-session / single-instrument
            if (config.sessionCount() > 1) {
                results.add(runScenario("multi-session/single-instrument", config,
                        clients,
                        new String[]{SYMBOLS[0]},
                        resetService));
            }

            // Scenario 3: single-session / multi-instrument
            if (config.instrumentCount() > 1) {
                results.add(runScenario("single-session/multi-instrument", config,
                        new FixTestClient[]{clients[0]},
                        Arrays.copyOf(SYMBOLS, config.instrumentCount()),
                        resetService));
            }

            writeResults(config, results);
        } finally {
            for (final FixTestClient c : clients) {
                c.stop();
            }
            ctx.close();
        }
    }

    // -------------------------------------------------------------------------
    // Scenario execution
    // -------------------------------------------------------------------------

    private static ScenarioResult runScenario(
            final String name, final BenchmarkConfig config,
            final FixTestClient[] clients, final String[] symbols,
            final TestResetService resetService) throws Exception {

        LOG.info("--- {} | warmup={}s ---", name, config.warmupSeconds());
        runPhase("WARMUP", config.warmupSeconds(), config.ordersPerSecond(), clients, symbols);
        resetService.resetAll();
        for (final FixTestClient c : clients) {
            c.clearCaptured();
        }

        LOG.info("--- {} | measure={}s ---", name, config.measurementSeconds());
        long[] latenciesNs = runPhase("MEASURE", config.measurementSeconds(),
                config.ordersPerSecond(), clients, symbols);

        Arrays.sort(latenciesNs);
        ScenarioResult result = ScenarioResult.compute(name, config.ordersPerSecond(),
                config.measurementSeconds(), latenciesNs);

        LOG.info("RESULT {} ops={} p50={}ms p95={}ms p99={}ms p999={}ms max={}ms",
                name, String.format("%.1f", result.actualOps()),
                fmt(result.p50Ms()), fmt(result.p95Ms()), fmt(result.p99Ms()),
                fmt(result.p999Ms()), fmt(result.maxMs()));

        resetService.resetAll();
        for (final FixTestClient c : clients) {
            c.clearCaptured();
        }
        return result;
    }

    /// Sends `durationSeconds × opsPerSecond` orders at the target rate and
    /// returns an unsorted array of round-trip latencies in nanoseconds.
    ///
    /// A background drain thread receives exec reports concurrently with the
    /// send loop so each latency sample reflects the true network + matching
    /// round-trip time, not "time until we polled for the result."
    private static long[] runPhase(
            final String tag, final int durationSeconds, final int opsPerSecond,
            final FixTestClient[] clients, final String[] symbols) {

        int total = durationSeconds * opsPerSecond;
        long[] sendTimesNs = new long[total];
        long[] latenciesNs = new long[total];
        String[] clOrdIds  = new String[total];
        for (int i = 0; i < total; i++) {
            clOrdIds[i] = tag + "-" + i;
        }

        // Drain exec reports as they arrive so latency = true round-trip.
        Thread drain = new Thread(() -> {
            for (int i = 0; i < total; i++) {
                clients[i % clients.length]
                        .awaitExecReport(clOrdIds[i], java.time.Duration.ofSeconds(30));
                latenciesNs[i] = System.nanoTime() - sendTimesNs[i];
            }
        }, tag + "-drain");
        drain.setDaemon(true);
        drain.start();

        long intervalNs = TimeUnit.SECONDS.toNanos(1) / opsPerSecond;
        long nextSendNs = System.nanoTime();

        for (int i = 0; i < total; i++) {
            long now = System.nanoTime();
            if (now < nextSendNs) {
                LockSupport.parkNanos(nextSendNs - now);
            }
            nextSendNs += intervalNs;

            FixTestClient client = clients[i % clients.length];
            String symbol        = symbols[i % symbols.length];
            NewOrderSingleEncoder order = buildOrder(clOrdIds[i], symbol, i);
            sendTimesNs[i] = System.nanoTime();
            client.send(order);
        }

        try {
            drain.join(TimeUnit.SECONDS.toMillis((long) durationSeconds * 2 + 30));
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return latenciesNs;
    }

    private static NewOrderSingleEncoder buildOrder(final String clOrdId, final String symbol,
                                                     final int index) {
        // Alternate far bid / ask prices so orders never cross.
        char side   = (index % 2 == 0) ? '1' : '2';
        String price = (index % 2 == 0) ? "90" : "110";
        return ArtioNewOrderSingleBuilder.create()
                .clOrdId(clOrdId)
                .symbol(symbol)
                .side(side)
                .orderType('2')
                .quantity(new BigDecimal("1"))
                .price(new BigDecimal(price))
                .build();
    }

    // -------------------------------------------------------------------------
    // Bootstrap helpers
    // -------------------------------------------------------------------------

    private static FixTestClient[] createClients(final BenchmarkConfig config, final int oePort) {
        FixTestClient[] clients = new FixTestClient[config.sessionCount()];
        for (int i = 0; i < config.sessionCount(); i++) {
            clients[i] = new FixTestClient("localhost", oePort, CLIENT_IDS[i], ACCEPTOR);
            clients[i].start();
            LOG.info("Connected: {}", CLIENT_IDS[i]);
        }
        return clients;
    }

    private static void validateConfig(final BenchmarkConfig config) {
        if (config.instrumentCount() < 1 || config.instrumentCount() > SYMBOLS.length) {
            throw new IllegalArgumentException(
                    "benchmark.instruments must be 1–" + SYMBOLS.length);
        }
        if (config.sessionCount() < 1 || config.sessionCount() > CLIENT_IDS.length) {
            throw new IllegalArgumentException(
                    "benchmark.sessions must be 1–" + CLIENT_IDS.length);
        }
        if (config.ordersPerSecond() < 1) {
            throw new IllegalArgumentException("benchmark.ops must be >= 1");
        }
        if (config.warmupSeconds() < 0 || config.measurementSeconds() < 1) {
            throw new IllegalArgumentException(
                    "benchmark.warmup must be >= 0 and benchmark.duration >= 1");
        }
    }

    // -------------------------------------------------------------------------
    // Output
    // -------------------------------------------------------------------------

    static void writeResults(final BenchmarkConfig config, final List<ScenarioResult> results)
            throws IOException {
        Path out = Path.of(config.outputPath());
        if ("csv".equalsIgnoreCase(config.outputFormat())) {
            writeCsv(out, results);
        } else {
            writeJson(out, config, results);
        }
        LOG.info("Results written to {}", out.toAbsolutePath());
    }

    private static void writeJson(final Path out, final BenchmarkConfig config,
                                  final List<ScenarioResult> results) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"timestamp\": \"").append(Instant.now()).append("\",\n");
        sb.append("  \"config\": {\n");
        sb.append("    \"ordersPerSecond\": ").append(config.ordersPerSecond()).append(",\n");
        sb.append("    \"warmupSeconds\": ").append(config.warmupSeconds()).append(",\n");
        sb.append("    \"measurementSeconds\": ").append(config.measurementSeconds()).append(",\n");
        sb.append("    \"instrumentCount\": ").append(config.instrumentCount()).append(",\n");
        sb.append("    \"sessionCount\": ").append(config.sessionCount()).append("\n");
        sb.append("  },\n");
        sb.append("  \"scenarios\": [\n");
        for (int i = 0; i < results.size(); i++) {
            ScenarioResult r = results.get(i);
            sb.append("    {\n");
            sb.append("      \"name\": \"").append(r.name()).append("\",\n");
            sb.append("      \"targetOps\": ").append(r.targetOps()).append(",\n");
            sb.append("      \"actualOps\": ").append(fmt(r.actualOps())).append(",\n");
            sb.append("      \"totalOrders\": ").append(r.totalOrders()).append(",\n");
            sb.append("      \"latencyMs\": {\n");
            sb.append("        \"p50\":  ").append(fmt(r.p50Ms())).append(",\n");
            sb.append("        \"p95\":  ").append(fmt(r.p95Ms())).append(",\n");
            sb.append("        \"p99\":  ").append(fmt(r.p99Ms())).append(",\n");
            sb.append("        \"p999\": ").append(fmt(r.p999Ms())).append(",\n");
            sb.append("        \"max\":  ").append(fmt(r.maxMs())).append("\n");
            sb.append("      }\n");
            sb.append("    }");
            if (i < results.size() - 1) {
                sb.append(",");
            }
            sb.append("\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        Files.writeString(out, sb.toString());
    }

    private static void writeCsv(final Path out, final List<ScenarioResult> results) throws IOException {
        try (PrintWriter pw = new PrintWriter(Files.newBufferedWriter(out))) {
            pw.println("scenario,targetOps,actualOps,totalOrders,p50Ms,p95Ms,p99Ms,p999Ms,maxMs");
            for (final ScenarioResult r : results) {
                pw.printf("%s,%d,%s,%d,%s,%s,%s,%s,%s%n",
                        r.name(), r.targetOps(), fmt(r.actualOps()), r.totalOrders(),
                        fmt(r.p50Ms()), fmt(r.p95Ms()), fmt(r.p99Ms()),
                        fmt(r.p999Ms()), fmt(r.maxMs()));
            }
        }
    }

    private static String fmt(final double v) {
        return String.format("%.2f", v);
    }
}
