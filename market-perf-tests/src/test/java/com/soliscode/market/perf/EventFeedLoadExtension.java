/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.perf;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.soliscode.market.test.BootJars;

/// T-0194 (ADR-037 rule I-7): runs the market event feed's Kafka output — the real
/// `market-event-feed` boot jar, in its own JVM — over a perf gate's venue while the gate measures.
///
/// Off unless `-Dmarket.perf.event-feed.bootstrap=<host:port>` names the Kafka cluster, so the
/// same gate gives the baseline (no feed) and the with-feed measurement. The feed reads the
/// gate's venue queues (from the Spring context's `market.persistence.*` and
/// `market.admin.broadcast.log-path`) and runs with the I-4 settings agreed for a macOS dev host:
/// `nice 10`, `-XX:ActiveProcessorCount=2`, `-Xmx512m` (cgroup / `taskset` pinning is Linux-only,
/// documented in ADR-037). While the gate runs it samples the feed's event-log lag from Actuator
/// every 100 ms and logs `PERF feed max_event_log_lag=<n> samples=<n>` when the class ends, so a
/// broker outage during the run shows up as lag.
///
/// Register on a gate after `SpringExtension` (the class's `@SpringBootTest` does that).
///
/// Thread safety: JUnit calls the callbacks on its thread; the sampler has its own.
public final class EventFeedLoadExtension implements BeforeAllCallback, AfterAllCallback {

    /// The Kafka cluster; unset = baseline run, no feed.
    public static final String BOOTSTRAP_PROPERTY = "market.perf.event-feed.bootstrap";

    private static final Logger LOG = LoggerFactory.getLogger(EventFeedLoadExtension.class);
    private static final Pattern VALUE = Pattern.compile("\"value\"\\s*:\\s*(-?[0-9.Ee+]+)");
    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(60);

    private @Nullable Process feed;
    private @Nullable ScheduledExecutorService sampler;
    private final AtomicLong maxLag = new AtomicLong();
    private final AtomicLong samples = new AtomicLong();
    private int httpPort;

    /// Creates the extension.
    public EventFeedLoadExtension() {
    }

    @Override
    public void beforeAll(final ExtensionContext context) throws Exception {
        String bootstrap = System.getProperty(BOOTSTRAP_PROPERTY, "");
        if (bootstrap.isBlank()) {
            LOG.info("PERF feed disabled (baseline run)");
            return;
        }
        Environment env = SpringExtension.getApplicationContext(context).getEnvironment();
        Path work = Files.createTempDirectory("perf-event-feed-");
        httpPort = freePort();
        List<String> command = new ArrayList<>(List.of("nice", "-n", "10",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:ActiveProcessorCount=2", "-Xms512m", "-Xmx512m",
                "--enable-preview", "--sun-misc-unsafe-memory-access=allow", "-XX:+EnableDynamicAgentLoading",
                "-Xshare:off", "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
                "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
                "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
                "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
                "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                "-jar", feedJar().toString(),
                "--server.port=" + httpPort,
                "--market.event-feed.venue-id=PERF",
                "--market.event-feed.bootstrap-servers=" + bootstrap,
                "--market.event-feed.command-log-path="
                        + env.getRequiredProperty("market.persistence.command-log-path"),
                "--market.event-feed.event-log-path="
                        + env.getRequiredProperty("market.persistence.event-log-path"),
                "--market.event-feed.admin-broadcast-path="
                        + env.getRequiredProperty("market.admin.broadcast.log-path"),
                "--market.event-feed.checkpoint-file=" + work.resolve("feed.checkpoint"),
                "--market.event-feed.status-interval-millis=100"));
        LOG.info("PERF feed starting: {}", String.join(" ", command));
        feed = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(work.resolve("event-feed.log").toFile()).start();
        awaitHealthy(work);
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "perf-feed-lag-sampler");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleAtFixedRate(this::sampleLag, 0, 100, TimeUnit.MILLISECONDS);
        sampler = executor;
        LOG.info("PERF feed started (bootstrap={}, log={})", bootstrap, work.resolve("event-feed.log"));
    }

    @Override
    public void afterAll(final ExtensionContext context) throws Exception {
        ScheduledExecutorService executor = sampler;
        if (executor != null) {
            executor.shutdownNow();
        }
        Process process = feed;
        if (process == null) {
            return;
        }
        LOG.info("PERF feed max_event_log_lag={} samples={}", maxLag.get(), samples.get());
        process.destroy();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }
    }

    private void sampleLag() {
        String body = httpGet("/actuator/metrics/market.event.feed.source.lag?tag=source:event-log");
        Matcher value = VALUE.matcher(body);
        if (value.find()) {
            double lag = Double.parseDouble(value.group(1));
            if (!Double.isNaN(lag)) {
                maxLag.accumulateAndGet((long) lag, Math::max);
                samples.incrementAndGet();
            }
        }
    }

    private void awaitHealthy(final Path work) {
        long deadline = System.nanoTime() + HEALTH_TIMEOUT.toNanos();
        while (!httpGet("/actuator/health").contains("\"UP\"")) {
            Process process = feed;
            if (process == null || !process.isAlive() || System.nanoTime() > deadline) {
                throw new IllegalStateException("event feed did not become healthy; see "
                        + work.resolve("event-feed.log"));
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(250));
        }
    }

    private String httpGet(final String path) {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + httpPort + path))
                    .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
        } catch (final IOException e) {
            return "";
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    private static Path feedJar() {
        String override = System.getProperty("market.perf.event-feed.jar");
        Path jar = override != null ? Path.of(override)
                : BootJars.in(Path.of("..", "market-event-feed", "target"), "market-event-feed");
        if (!Files.exists(jar)) {
            throw new IllegalStateException("market-event-feed boot jar not found at " + jar
                    + " — run `mvn -DskipTests -Djacoco.check.skip=true install` first");
        }
        return jar;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
