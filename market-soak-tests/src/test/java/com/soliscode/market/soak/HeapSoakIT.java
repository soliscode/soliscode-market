/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.soak;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0271 — the venue runs for as long as it runs: its live heap levels off under a steady order
/// flow, set by the open orders and the retention windows, not by every order since it started.
///
/// The venue runs as its own process (a release's `market-app` boot jar, Topology A, continuous
/// trading), as a deployment runs it ([SoakRun]: which release, how long, where the evidence goes).
/// Market makers re-quote both sides of their instruments every 250 ms (a cancel and a new order
/// each side), and takers cross the quotes with immediate-or-cancel orders. Every
/// [#SAMPLE_SECONDS] the venue is collected (`jcmd GC.run`) and its live heap read
/// (`GC.heap_info`); every [#HISTOGRAM_MINUTES] its class histogram is kept. The run fails if the
/// live heap still grows over its second half by more than [#MAX_SLOPE_MB_PER_MINUTE].
///
/// | Property | Default | |
/// |----------|---------|---|
/// | `market.soak.length` | `short` | `short` runs 20 minutes, `full` 390 (6.5 h) |
/// | `market.soak.minutes` | by length | how long the load runs |
/// | `market.soak.instruments` | 100 | instruments, each quoted by one market maker |
/// | `market.soak.makers` | 10 | market-maker sessions |
/// | `market.soak.takers` | 4 | taker sessions |
/// | `market.soak.taker-orders-per-second` | 50 | each taker's orders a second |
/// | `market.soak.heap` | 2g | the venue's `-Xmx` |
/// | `market.soak.max-slope` | 0.5 | MB a minute the live heap may grow over the second half |
/// | `market.soak.venue-args` | none | more venue arguments (`--key=value`, space-separated) |
///
/// Output under `market-soak-tests/target/soak/<time>-HeapSoakIT/`: [SoakRun]'s files, and
/// `market.yml`, `venue.log`, `gc.log`, `heap.csv` (elapsed seconds, live MB, orders, cancels,
/// trades) and `histo-<minute>.txt`.
///
/// Run: `scripts/release/soak-suite.sh`, or `mvn -o verify -pl market-soak-tests
/// -Dskip.soak.tests=false -Dmarket.soak.version=0.1.N -Dit.test=HeapSoakIT [-Dmarket.soak.length=full]`.
class HeapSoakIT {

    private static final Logger LOG = LoggerFactory.getLogger(HeapSoakIT.class);
    private static final int SHORT_MINUTES = 20;
    private static final int FULL_MINUTES = 390;
    private static final int INSTRUMENTS = Integer.getInteger("market.soak.instruments", 100);
    private static final int MAKERS = Integer.getInteger("market.soak.makers", 10);
    private static final int TAKERS = Integer.getInteger("market.soak.takers", 4);
    private static final int TAKER_RATE = Integer.getInteger("market.soak.taker-orders-per-second", 50);
    private static final String HEAP = System.getProperty("market.soak.heap", "2g");
    private static final double MAX_SLOPE_MB_PER_MINUTE =
            Double.parseDouble(System.getProperty("market.soak.max-slope", "0.5"));
    private static final String VENUE_ARGS = System.getProperty("market.soak.venue-args", "");
    private static final int SAMPLE_SECONDS = 60;
    private static final int HISTOGRAM_MINUTES = 10;
    private static final long REQUOTE_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final Pattern HEAP_USED = Pattern.compile("used (\\d+)K");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HH:mm:ss.SSS");

    private final AtomicLong orders = new AtomicLong();
    private final AtomicLong cancels = new AtomicLong();
    private volatile boolean running = true;
    private int minutes;

    @Test
    void theLiveHeapLevelsOffUnderASteadyOrderFlow() throws Exception {
        try (SoakRun run = SoakRun.start(HeapSoakIT.class, SHORT_MINUTES, FULL_MINUTES)) {
            minutes = run.minutes();
            try {
                soak(run);
                run.pass();
            } catch (final Exception | AssertionError e) {
                run.fail(e);
                throw e;
            }
        }
    }

    private void soak(final SoakRun run) throws Exception {
        Path root = run.dir();
        int oePort = freePort();
        Path config = root.resolve("market.yml");
        Files.writeString(config, config(root, oePort));
        Process venue = launch(root, config, run.jar());
        List<SoakFixSession> sessions = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        try {
            awaitReady(root.resolve("market.ready"), venue, Duration.ofMinutes(3));
            List<SoakFixSession> makers = new ArrayList<>();
            List<SoakFixSession> takers = new ArrayList<>();
            for (int m = 0; m < MAKERS; m++) {
                makers.add(session("MM" + m, oePort));
            }
            for (int t = 0; t < TAKERS; t++) {
                takers.add(session("TK" + t, oePort));
            }
            sessions.addAll(makers);
            sessions.addAll(takers);
            // Past the per-logon window (T-0123), in which an order just after the Logon can be dropped.
            LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(2));
            for (int m = 0; m < MAKERS; m++) {
                SoakFixSession maker = makers.get(m);
                int first = m * INSTRUMENTS / MAKERS;
                int last = (m + 1) * INSTRUMENTS / MAKERS;
                threads.add(start("maker-" + m, () -> quote(maker, first, last)));
            }
            for (int t = 0; t < TAKERS; t++) {
                SoakFixSession taker = takers.get(t);
                threads.add(start("taker-" + t, () -> take(taker)));
            }
            List<double[]> samples = sample(root, venue, sessions);
            running = false;
            for (final Thread thread : threads) {
                thread.join(5_000L);
            }
            report(run, samples, sessions, venue);
        } finally {
            running = false;
            for (final SoakFixSession session : sessions) {
                session.close();
            }
            venue.destroy();
            if (!venue.waitFor(20, TimeUnit.SECONDS)) {
                venue.destroyForcibly();
            }
        }
    }

    private List<double[]> sample(final Path root, final Process venue, final List<SoakFixSession> sessions)
            throws IOException, InterruptedException {
        List<double[]> samples = new ArrayList<>();
        Path csv = root.resolve("heap.csv");
        Files.writeString(csv, "seconds,live_mb,orders,cancels,trades\n");
        long start = System.nanoTime();
        long end = start + TimeUnit.MINUTES.toNanos(minutes);
        int nextHistogram = 0;
        while (System.nanoTime() < end) {
            LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(SAMPLE_SECONDS));
            assertThat(venue.isAlive()).as("the venue is running").isTrue();
            double seconds = (System.nanoTime() - start) / 1e9;
            jcmd(venue, "GC.run");
            double liveMb = liveHeapMb(venue);
            long trades = 0;
            for (final SoakFixSession s : sessions) {
                trades += s.reports('F');
            }
            samples.add(new double[] {seconds, liveMb});
            Files.writeString(csv, String.format("%.0f,%.1f,%d,%d,%d%n", seconds, liveMb, orders.get(), cancels.get(),
                    trades), StandardCharsets.UTF_8, StandardOpenOption.APPEND);
            LOG.info("SOAK t={}s live={} MB orders={} cancels={} fills={}", String.format("%.0f", seconds),
                    String.format("%.1f", liveMb), orders.get(), cancels.get(), trades);
            int minute = (int) (seconds / 60);
            if (minute >= nextHistogram) {
                Files.writeString(root.resolve(String.format("histo-%04d.txt", minute)), top(jcmd(venue,
                        "GC.class_histogram"), 40));
                nextHistogram = minute + HISTOGRAM_MINUTES;
            }
        }
        return samples;
    }

    private void report(final SoakRun run, final List<double[]> samples, final List<SoakFixSession> sessions,
            final Process venue) {
        Path root = run.dir();
        assertThat(samples).as("heap samples").hasSizeGreaterThanOrEqualTo(4);
        List<double[]> secondHalf = samples.subList(samples.size() / 2, samples.size());
        double slope = slopePerMinute(secondHalf);
        double first = samples.get(0)[1];
        double last = samples.get(samples.size() - 1)[1];
        double max = samples.stream().mapToDouble(s -> s[1]).max().orElse(0);
        long trades = 0;
        long rejects = 0;
        long refused = 0;
        for (final SoakFixSession s : sessions) {
            trades += s.reports('F');
            rejects += s.rejects();
            refused += s.reports('8');
        }
        LOG.info("PERF soak minutes={} orders={} cancels={} fills={} refused={} rejects={} live_mb first={} last={} "
                + "max={} second_half_slope_mb_per_min={} dir={}", minutes, orders.get(), cancels.get(), trades,
                refused, rejects, String.format("%.1f", first), String.format("%.1f", last),
                String.format("%.1f", max), String.format("%.3f", slope), root);
        run.measure("orders", orders.get());
        run.measure("cancels", cancels.get());
        run.measure("trades", trades);
        run.measure("refused", refused);
        run.measure("rejects", rejects);
        run.measure("live_mb_first", String.format("%.1f", first));
        run.measure("live_mb_last", String.format("%.1f", last));
        run.measure("live_mb_max", String.format("%.1f", max));
        run.measure("slope_mb_per_min", String.format("%.3f", slope));
        run.measure("summary", String.format("live heap %.0f MB at the end (max %.0f), second-half slope %.3f MB/min, "
                + "%d orders, %d trades", last, max, slope, orders.get(), trades));
        assertThat(venue.isAlive()).as("the venue is running").isTrue();
        assertThat(trades).as("trades").isPositive();
        assertThat(refused).as("orders refused").isZero();
        assertThat(rejects).as("session and business rejects").isZero();
        assertThat(slope).as("the live heap's growth over the second half (MB/min); see %s", root)
                .isLessThan(MAX_SLOPE_MB_PER_MINUTE);
    }

    /// Re-quotes both sides of instruments `first` to `last` (exclusive) every 250 ms: the last
    /// quote of each side is cancelled, a new one entered.
    private void quote(final SoakFixSession maker, final int first, final int last) {
        String[] bids = new String[last - first];
        String[] asks = new String[last - first];
        long n = 0;
        long next = System.nanoTime();
        while (running) {
            for (int i = first; i < last; i++) {
                String symbol = symbol(i);
                int k = i - first;
                if (bids[k] != null) {
                    cancel(maker, bids[k], '1', symbol, ++n);
                    cancel(maker, asks[k], '2', symbol, ++n);
                }
                bids[k] = maker + "-" + (++n);
                order(maker, bids[k], '1', symbol, "99", "100", '0');
                asks[k] = maker + "-" + (++n);
                order(maker, asks[k], '2', symbol, "101", "100", '0');
            }
            next += REQUOTE_NANOS;
            LockSupport.parkNanos(Math.max(0, next - System.nanoTime()));
        }
    }

    /// Crosses a random instrument's quote every `1 / TAKER_RATE` seconds, immediate-or-cancel.
    private void take(final SoakFixSession taker) {
        long n = 0;
        long interval = TimeUnit.SECONDS.toNanos(1) / TAKER_RATE;
        long next = System.nanoTime();
        while (running) {
            boolean buy = (++n & 1) == 0;
            order(taker, taker + "-" + n, buy ? '1' : '2', symbol(ThreadLocalRandom.current().nextInt(INSTRUMENTS)),
                    buy ? "101" : "99", "1", '3');
            next += interval;
            LockSupport.parkNanos(Math.max(0, next - System.nanoTime()));
        }
    }

    private void order(final SoakFixSession session, final String clOrdId, final char side, final String symbol,
            final String price, final String quantity, final char timeInForce) {
        session.send("D", "11=" + clOrdId + "\u000155=" + symbol + "\u000154=" + side + "\u000138=" + quantity
                + "\u000140=2\u000144=" + price + "\u000159=" + timeInForce + "\u000160=" + now() + "\u0001");
        orders.incrementAndGet();
    }

    private void cancel(final SoakFixSession session, final String origClOrdId, final char side, final String symbol,
            final long n) {
        session.send("F", "11=" + session + "-c" + n + "\u000141=" + origClOrdId + "\u000155=" + symbol + "\u000154="
                + side + "\u000138=100\u000160=" + now() + "\u0001");
        cancels.incrementAndGet();
    }

    private static String now() {
        return TIME.format(LocalDateTime.now(ZoneOffset.UTC));
    }

    private static String symbol(final int i) {
        return String.format("S%03d", i + 1);
    }

    private SoakFixSession session(final String name, final int port) throws IOException, InterruptedException {
        SoakFixSession session = new SoakFixSession(name + ".OE", "MARKET");
        assertThat(session.connect("127.0.0.1", port)).as("logon of " + name).isTrue();
        return session;
    }

    private static Thread start(final String name, final Runnable work) {
        Thread thread = new Thread(work, "soak-" + name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String config(final Path root, final int oePort) throws IOException {
        StringBuilder y = new StringBuilder();
        y.append("spring:\n  config:\n    import: \"classpath:application-features-full.yml\"\n");
        y.append("server:\n  port: ").append(freePort()).append('\n');
        y.append("market:\n");
        y.append("  trading-schedule:\n    mode: \"CONTINUOUS\"\n");
        y.append("  risk:\n");
        for (final String key : List.of("max-net-long-position", "max-net-short-position", "max-gross-position",
                "max-daily-qty", "max-daily-notional", "max-open-exposure", "max-firm-open-exposure",
                "max-order-notional")) {
            y.append("    ").append(key).append(": 4000000000000000000\n");
        }
        y.append("  transport:\n    inbound-queue-capacity: 8192\n    outbound-queue-capacity: 8192\n");
        y.append("  matching:\n    order-state-pool-size: 100000\n");
        y.append("  pre-trade:\n    max-resting-orders: 2000\n");
        // Topology A has no persistence (its settlement reads the event stream): PersistenceRestartSystemTest
        // covers the venue that reads its event log.
        y.append("  persistence: { enabled: false }\n");
        y.append("  order-entry:\n    port: ").append(oePort).append('\n');
        y.append("  market-data:\n    port: ").append(freePort()).append('\n');
        y.append("  drop-copy:\n    port: ").append(freePort()).append('\n');
        y.append("  readiness-file: \"").append(root.resolve("market.ready")).append("\"\n");
        y.append("  work-dir: \"").append(root.resolve("work")).append("\"\n");
        y.append("  instruments:\n");
        for (int i = 0; i < INSTRUMENTS; i++) {
            y.append("  - { id: ").append(i + 1).append(", symbol: \"").append(symbol(i))
                    .append("\", tick: \"1\", lowest-price: \"1\", highest-price: \"100000000\", min-qty: 1, ")
                    .append("max-qty: 100000000, lot-size: 1, shard: 0 }\n");
        }
        y.append("  firms:\n");
        List<String> names = new ArrayList<>();
        for (int m = 0; m < MAKERS; m++) {
            names.add("MM" + m);
        }
        for (int t = 0; t < TAKERS; t++) {
            names.add("TK" + t);
        }
        for (int i = 0; i < names.size(); i++) {
            y.append("  - name: \"").append(names.get(i)).append("\"\n    id: ").append(i + 1).append('\n');
            y.append("    sessions:\n    - target-comp-id: \"").append(names.get(i)).append(".OE\"\n");
            y.append("      heartbeat-interval: 30\n      cancel-on-disconnect: false\n");
            y.append("      allowed-instruments: \"*\"\n");
        }
        y.append("  sessions:\n    acceptor-comp-id: \"MARKET\"\n");
        return y.toString();
    }

    private static Process launch(final Path root, final Path config, final Path jar) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("java", "-Xmx" + HEAP, "-Xms" + HEAP, "--enable-preview",
                "--sun-misc-unsafe-memory-access=allow", "-XX:+EnableDynamicAgentLoading", "-Xshare:off",
                "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
                "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
                "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
                "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
                "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                "-Xlog:gc:file=" + root.resolve("gc.log"),
                "-jar", jar.toAbsolutePath().toString(),
                "--spring.config.additional-location=file:" + config));
        for (final String arg : VENUE_ARGS.trim().split("\\s+")) {
            if (!arg.isEmpty()) {
                cmd.add(arg);
            }
        }
        LOG.info("Launching the venue: {}", String.join(" ", cmd));
        return new ProcessBuilder(cmd).directory(root.toFile()).redirectErrorStream(true)
                .redirectOutput(root.resolve("venue.log").toFile()).start();
    }

    private static void awaitReady(final Path ready, final Process venue, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!Files.exists(ready)) {
            assertThat(venue.isAlive()).as("the venue started").isTrue();
            assertThat(System.nanoTime()).as("the venue is ready in %s", timeout).isLessThan(deadline);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(200));
        }
    }

    private static double liveHeapMb(final Process venue) throws IOException, InterruptedException {
        Matcher m = HEAP_USED.matcher(jcmd(venue, "GC.heap_info"));
        assertThat(m.find()).as("the venue's heap info").isTrue();
        return Long.parseLong(m.group(1)) / 1024.0;
    }

    private static String jcmd(final Process venue, final String command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("jcmd", Long.toString(venue.pid()), command).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        p.waitFor(60, TimeUnit.SECONDS);
        return out;
    }

    private static String top(final String histogram, final int lines) {
        String[] all = histogram.split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(all.length, lines + 3); i++) {
            out.append(all[i]).append('\n');
        }
        return out.toString();
    }

    /// The least-squares slope of the live heap, in MB a minute.
    static double slopePerMinute(final List<double[]> samples) {
        double n = samples.size();
        double sx = 0;
        double sy = 0;
        double sxx = 0;
        double sxy = 0;
        for (final double[] s : samples) {
            double x = s[0] / 60.0;
            sx += x;
            sy += s[1];
            sxx += x * x;
            sxy += x * s[1];
        }
        double d = n * sxx - sx * sx;
        return d == 0 ? 0 : (n * sxy - sx * sy) / d;
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
