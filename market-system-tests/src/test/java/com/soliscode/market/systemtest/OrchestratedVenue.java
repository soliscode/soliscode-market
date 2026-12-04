/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.BootJars;
import com.soliscode.market.test.orchestrator.OrchestratorProcessFixture;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;

/// T-0092 — what the orchestrator-driven system tests (Topology C, D, rolling deploy, failover,
/// migration, chaos) share: the venue overlay, a deploy through the coordinator's REST API, the
/// agents' process control, and waits on a venue's ports.
final class OrchestratedVenue {

    private static final Logger LOG = LoggerFactory.getLogger(OrchestratedVenue.class);
    private static final Pattern DEPLOY_ID = Pattern.compile("\"deployId\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern PID = Pattern.compile("\"pid\"\\s*:\\s*(\\d+)");
    private static final Pattern OVERALL = Pattern.compile("\"overall\"\\s*:\\s*\"([A-Z_]+)\"");
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private OrchestratedVenue() {
    }

    /// Gives a test a stable, empty work directory. The previous run's is kept beside it, renamed
    /// with the time it was set aside (surefire reruns a failed test at once, and the logs of the
    /// first attempt are the ones that explain it); only the last three are kept.
    static void cleanWorkDir(final Path workDir) throws IOException {
        if (Files.exists(workDir)) {
            Files.move(workDir, workDir.resolveSibling(workDir.getFileName() + "-" + System.currentTimeMillis()));
        }
        String prefix = workDir.getFileName() + "-";
        try (var siblings = Files.list(workDir.getParent())) {
            List<Path> kept = siblings.filter(p -> p.getFileName().toString().startsWith(prefix))
                .sorted(Comparator.comparing(Path::toString).reversed()).toList();
            for (final Path old : kept.subList(Math.min(3, kept.size()), kept.size())) {
                try (var paths = Files.walk(old)) {
                    paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                }
            }
        }
        Files.createDirectories(workDir);
    }

    /// A media driver in this JVM, as a host's.
    static MediaDriver launchDriver(final String name) {
        return MediaDriver.launchEmbedded(new MediaDriver.Context()
            .aeronDirectoryName(Path.of("/tmp", "aeron-" + name + "-" + UUID.randomUUID()).toString())
            .threadingMode(ThreadingMode.SHARED)
            .dirDeleteOnStart(true)
            .dirDeleteOnShutdown(true));
    }

    /// The system properties that put a simulated host's processes on its own media driver.
    static Map<String, String> onDriver(final MediaDriver driver) {
        String dir = driver.aeronDirectoryName();
        return Map.of(
            "market.artio.aeron-directory", dir,
            "market.transport.matching-channel.aeron.directory", dir,
            "market.transport.matching-channel.cluster.directory", dir,
            "market.admin.broadcast-channel.aeron.directory", dir,
            "market.aggregation.aeron-dir", dir);
    }

    /// The Aeron channels' ports: below the port allocator's ranges, one block per test fork.
    static int aeronBasePort() {
        int fork = Integer.parseInt(System.getProperty("surefire.forkNumber", "1"));
        return 30_000 + 200 * fork;
    }

    static Path bootJar(final String module) {
        Path jar = BootJars.in(Path.of("..", module, "target"), module);
        if (!Files.exists(jar)) {
            throw new IllegalStateException(jar + " not found: run the gated install first");
        }
        return jar;
    }

    /// Applies the fixture's manifest to the coordinator and returns the deploy's id.
    static String applyManifest(final OrchestratorProcessFixture fixture) throws IOException {
        return applyManifest(fixture, List.of());
    }

    /// Applies the fixture's manifest, deploying `roles` only (wire names); every role if empty.
    static String applyManifest(final OrchestratorProcessFixture fixture, final List<String> roles)
            throws IOException {
        String manifestJson = json(new org.yaml.snakeyaml.Yaml().load(Files.readString(fixture.manifestPath())));
        String response = post(fixture.coordinatorBaseUrl() + "/coordinator/v1/manifests/apply",
            "{\"manifest\":" + manifestJson + ",\"operator\":\"system-test\",\"roles\":" + json(roles) + "}",
            fixture.bearerToken());
        Matcher id = DEPLOY_ID.matcher(response);
        if (!id.find()) {
            throw new IllegalStateException("manifest not applied: " + response);
        }
        return id.group(1);
    }

    /// T-0266: applies a manifest file, deploying `roles` only, and returns the coordinator's answer
    /// as it is (a deploy id, or a refusal).
    static String applyManifestFile(final OrchestratorProcessFixture fixture, final Path manifest,
            final List<String> roles) throws IOException {
        String manifestJson = json(new org.yaml.snakeyaml.Yaml().load(Files.readString(manifest)));
        return post(fixture.coordinatorBaseUrl() + "/coordinator/v1/manifests/apply",
            "{\"manifest\":" + manifestJson + ",\"operator\":\"system-test\",\"roles\":" + json(roles) + "}",
            fixture.bearerToken());
    }

    /// Advances the deploy until it completes.
    ///
    /// @throws IllegalStateException if it fails, is aborted or rolled back, or does not complete
    ///     within `timeout`
    static void awaitDeployCompleted(final OrchestratorProcessFixture fixture, final String deployId,
            final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        String last = "";
        while (System.nanoTime() < deadline) {
            last = post(fixture.coordinatorBaseUrl() + "/coordinator/v1/deploys/" + deployId + "/advance", "",
                fixture.bearerToken());
            Matcher overall = OVERALL.matcher(last);
            String state = overall.find() ? overall.group(1) : "";
            if ("COMPLETED".equals(state)) {
                return;
            }
            if ("FAILED".equals(state) || "ABORTED".equals(state) || "ROLLED_BACK".equals(state)) {
                throw new IllegalStateException("deploy " + deployId + " ended " + state + ": " + last);
            }
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
        }
        throw new IllegalStateException("deploy " + deployId + " not completed within " + timeout + ": " + last);
    }

    /// Asks a host's agent to stop one of its processes.
    static void stopProcess(final OrchestratorProcessFixture fixture, final String hostId, final String role) {
        post(fixture.agentBaseUrl(hostId) + "/agent/v1/processes/" + role + "/stop", "", fixture.bearerToken());
    }

    /// Stops every process (`<host>:<role>`) through its agent, best effort: an agent leaves its
    /// processes running when it stops (an agent restart must not take the venue down).
    static void stopAll(final OrchestratorProcessFixture fixture, final List<String> processes) {
        for (final String process : processes) {
            String[] parts = process.split(":");
            try {
                stopProcess(fixture, parts[0], parts[1]);
            } catch (final RuntimeException e) {
                LOG.warn("Stopping {} failed: {}", process, e.toString());
            }
        }
    }

    /// The process id of each process (`<host>:<role>`), from its agent; for killing a process
    /// outright, and for a teardown that does not rely on the agents.
    static Map<String, Long> pids(final OrchestratorProcessFixture fixture, final List<String> processes) {
        Map<String, Long> pids = new java.util.LinkedHashMap<>();
        for (final String process : processes) {
            String[] parts = process.split(":");
            Matcher pid = PID.matcher(get(fixture.agentBaseUrl(parts[0]) + "/agent/v1/processes/" + parts[1]
                + "/status", fixture.bearerToken()));
            if (pid.find()) {
                pids.put(process, Long.parseLong(pid.group(1)));
            }
        }
        return pids;
    }

    /// Kills a process outright (SIGKILL).
    static void kill(final long pid) {
        ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
    }

    static String post(final String url, final String body, final String token) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
        return send(request, token, url);
    }

    static String get(final String url, final String token) {
        return send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET(), token, url);
    }

    private static String send(final HttpRequest.Builder request, final String token, final String url) {
        if (!token.isEmpty()) {
            request.header("Authorization", "Bearer " + token);
        }
        try {
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString()).body();
        } catch (final IOException e) {
            throw new IllegalStateException(url + " failed", e);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /// Waits until something listens on `localhost:port`.
    static void awaitListening(final int port, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (listening(port)) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(250).toNanos());
        }
        throw new IllegalStateException("nothing listened on " + port + " within " + timeout);
    }

    /// Waits until nothing listens on `localhost:port`.
    static void awaitNotListening(final int port, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!listening(port)) {
                return;
            }
            LockSupport.parkNanos(Duration.ofMillis(250).toNanos());
        }
        throw new IllegalStateException("something still listens on " + port + " after " + timeout);
    }

    static boolean listening(final int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("localhost", port), 500);
            return true;
        } catch (final IOException notListening) {
            return false;
        }
    }

    /// The venue overlay every role reads. `aeronDirectory` puts every process on one media
    /// driver; `null` leaves it to each host's system properties ([#onDriver]).
    /// ADR 041: waits until one member of the matching cluster reports itself the leader, and
    /// returns its id. Each member records its role in `<transportRoot>/cluster/member-<id>/role`;
    /// member `i` runs on `host-(i+1)` in the test manifests.
    ///
    /// @param transportRoot the coordinator's transport root
    /// @param timeout how long to wait
    /// @return the leader's member id
    static int awaitClusterLeader(final Path transportRoot, final Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (int id = 0; id < 3; id++) {
                Path role = transportRoot.resolve("cluster").resolve("member-" + id).resolve("role");
                try {
                    if (Files.exists(role) && "LEADER".equals(Files.readString(role).trim())) {
                        return id;
                    }
                } catch (final IOException e) {
                    // Being replaced: read it again.
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(50).toNanos());
        }
        throw new IllegalStateException("no matching cluster leader within " + timeout);
    }

    static String overlay(final int orderEntryPort, final int marketDataPort, final @Nullable String aeronDirectory) {
        List<String> lines = new ArrayList<>(List.of(
            "market:",
            "  config: { source: YAML }",
            // T-0513: every cluster deployment has an aggregation replica, on its host's media driver.
            "  aggregation: { checkpoint-interval: 1s" + (aeronDirectory != null ? ", aeron-dir: " + aeronDirectory
                : "") + " }",
            "  transport:",
            "    type: IN_PROCESS",
            "    inbound-queue-capacity: 4096",
            "    outbound-queue-capacity: 4096"));
        if (aeronDirectory != null) {
            lines.addAll(List.of(
                "    matching-channel:",
                "      aeron: { directory: " + aeronDirectory + " }",
                "      cluster: { directory: " + aeronDirectory + " }"));
        }
        lines.addAll(List.of(
            "  admin:",
            "    enabled: false"));
        if (aeronDirectory != null) {
            lines.addAll(List.of(
                "    broadcast-channel:",
                "      aeron: { directory: " + aeronDirectory + " }"));
        }
        lines.addAll(List.of(
            // ADR 041: followers elect a new leader 2 s after the last heartbeat (Aeron's default is 10 s).
            "  cluster: { leader-heartbeat-timeout-ms: 2000 }",
            "  trading-schedule: { timezone: UTC }",
            "  trading-scheduler:",
            "    publish-market-open-on-start: true",
            "  matching:",
            "    thread-count: 1",
            "    order-state-pool-size: 1024",
            "    max-price-levels-per-instrument: 500",
            "    stop-cascade-depth-limit: 8",
            "    stop-trigger-mode: DEFERRED",
            "    stop-trigger-batch-size: 10",
            "  order-entry: { port: " + orderEntryPort + " }",
            "  market-data: { port: " + marketDataPort + ", depth: 5, io-threads: 1 }",
            "  lease: { type: IN_MEMORY, ttl-seconds: 10, heartbeat-interval-seconds: 3 }",
            "  persistence: { enabled: false }",
            "  metrics: { enabled: false }",
            "  rate-limit: { enabled: false }",
            "  drop-copy: { enabled: false }",
            "  rfq: { enabled: false }",
            "  testing: { reset-enabled: false }",
            "  quiescence: { min-quiet-seconds: 1 }",
            "  artio:",
            "    external-driver: true"));
        if (aeronDirectory != null) {
            lines.add("    aeron-directory: " + aeronDirectory);
        }
        lines.addAll(List.of(
            "    market-data:",
            "      enabled: false",
            "  md-fix:",
            "    enabled: false",
            "  risk:",
            "    max-net-long-position: 1000000",
            "    max-net-short-position: 1000000",
            "    max-gross-position: 2000000",
            "    max-daily-qty: 1000000",
            "    max-daily-notional: 10000000000000",
            "    max-open-exposure: 10000000000000",
            "    max-firm-open-exposure: 10000000000000",
            "    max-order-notional: 10000000000000",
            "  firms:",
            "    - name: \"Test Firm\"",
            "      id: 1",
            "      smp-enabled: false",
            "      sessions:",
            "        - target-comp-id: TESTOE1",
            "          heartbeat-interval: 30",
            "          cancel-on-disconnect: false",
            "          allowed-instruments: \"*\"",
            "        - target-comp-id: TESTOE2",
            "          heartbeat-interval: 30",
            "          cancel-on-disconnect: false",
            "          allowed-instruments: \"*\"",
            "  sessions:",
            "    acceptor-comp-id: TESTMARKET",
            "    heartbeat-policy: SERVER_WINS",
            "    seq-num-reset-policy: CONTINUE",
            "    double-logon-policy: FORCE_LOGOUT_OLD",
            "    min-heartbeat-interval: 5",
            "    max-auth-failures: 5",
            "    auth-failure-window-seconds: 60",
            "    auth-lockout-seconds: 300",
            "  session:",
            "    store-type: MEMORY",
            "    reference-price: { store-type: NONE }",
            "  features:",
            "    order-types: [LIMIT]",
            "    time-in-force: [DAY]",
            "    sides: [BUY, SELL]",
            "    peg-types: []",
            "    exec-inst: []",
            "    mass-operations: []",
            "    quote-management: []",
            "    cross-and-multileg: []",
            "    post-trade: []",
            "    market-data: [SNAPSHOT]",
            "    pre-trade: []",
            "    session-layer: []",
            "    auxiliary-channels: []",
            "  instruments:",
            "    - id: 1",
            "      symbol: AAPL",
            "      tick: \"0.0001\"",
            "      lowest-price: \"0.0001\"",
            "      highest-price: \"100\"",
            "      min-qty: 1",
            "      max-qty: 1000000",
            "      lot-size: 1",
            "      shard: 0",
            "spring:",
            "  autoconfigure:",
            "    exclude:",
            "      - org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "      - org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
            "  main:",
            "    web-application-type: none",
            "    keep-alive: true"));
        return String.join("\n", lines) + "\n";
    }

    private static String json(final @Nullable Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof Map<?, ?> map) {
            List<String> members = new ArrayList<>();
            map.forEach((k, v) -> members.add(json(String.valueOf(k)) + ":" + json(v)));
            return "{" + String.join(",", members) + "}";
        }
        if (value instanceof List<?> list) {
            List<String> items = new ArrayList<>();
            list.forEach(v -> items.add(json(v)));
            return "[" + String.join(",", items) + "]";
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value.toString();
        }
        return "\"" + value.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
