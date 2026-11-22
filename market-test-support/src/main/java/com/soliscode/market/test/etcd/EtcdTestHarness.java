/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.test.etcd;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.test.process.HttpHealth;

import io.etcd.jetcd.Client;

/// T-0082 bare-process etcd test harness.
///
/// Provides a reliable, low-overhead path for tests that need to exercise
/// real etcd CAS, watch streams, and lease semantics. Spawns a local
/// `etcd` binary as a child `ProcessBuilder` process bound to ephemeral
/// 127.0.0.1 ports; waits on the etcd HTTP `/health` endpoint before
/// returning; SIGTERMs the process at teardown with a grace window before
/// escalating to SIGKILL.
///
/// **Usage**:
/// ```java
/// try (var handle = EtcdTestHarness.start()) {
///     Client client = handle.client();
///     // ... test code ...
/// }
/// ```
///
/// **Skipping when etcd is unavailable**: the harness probes `$PATH` and
/// the conventional Homebrew install paths (`/usr/local/bin/etcd`,
/// `/opt/homebrew/bin/etcd`) for the etcd binary. When none is found,
/// [#findBinary()] returns empty; tests should consult
/// [#isAvailable()] from a JUnit 5 `@EnabledIf` / `Assumptions.assumeTrue`
/// guard rather than failing the build. The expectation is that
/// developers install etcd via `brew install etcd` (macOS) /
/// `apt install etcd-server` (Debian/Ubuntu); CI runners install in their
/// workflow setup step.
///
/// **Why not Testcontainers**: T-0081 spike's IT hung 37 minutes on
/// Docker daemon during Testcontainers startup. Bare-process avoids
/// Docker daemon dependency entirely and matches the production
/// orchestrator's own primitive (ADR-026 — bare JVMs, no containers).
public final class EtcdTestHarness {

    private static final Logger LOG = LoggerFactory.getLogger(EtcdTestHarness.class);

    private static final List<String> FALLBACK_BINARY_PATHS = List.of(
        "/usr/local/bin/etcd",
        "/opt/homebrew/bin/etcd",
        "/usr/bin/etcd");

    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration HEALTH_POLL_INTERVAL = Duration.ofMillis(50);
    private static final Duration SIGTERM_GRACE = Duration.ofSeconds(5);

    private EtcdTestHarness() {}

    /// Resolves the etcd binary. Returns empty if none is found.
    ///
    /// @return the path to the etcd binary, or empty if none is on `$PATH`
    ///         or in the fallback locations
    public static Optional<Path> findBinary() {
        return findBinary(System.getenv("PATH"), FALLBACK_BINARY_PATHS);
    }

    /// The first executable `etcd` in the directories of a `PATH` value, then among the fallbacks.
    ///
    /// @param pathEnv the `PATH` value, if any
    /// @param fallbacks the binaries to try after it
    /// @return the binary, if one is found
    static Optional<Path> findBinary(final @Nullable String pathEnv, final List<String> fallbacks) {
        List<Path> candidates = new ArrayList<>();
        if (pathEnv != null) {
            for (final String dir : pathEnv.split(java.io.File.pathSeparator, -1)) {
                if (!dir.isEmpty()) {
                    candidates.add(Path.of(dir, "etcd"));
                }
            }
        }
        fallbacks.forEach(path -> candidates.add(Path.of(path)));
        return candidates.stream().filter(Files::isExecutable).findFirst();
    }

    /// Returns true if the etcd binary is available — call from test
    /// assumptions or `@EnabledIf` guards so the test skips cleanly when
    /// etcd isn't installed.
    ///
    /// @return `true` if an etcd binary was found
    public static boolean isAvailable() {
        return findBinary().isPresent();
    }

    /// Starts a single-node etcd on ephemeral 127.0.0.1 ports. Blocks
    /// until the etcd `/health` endpoint reports `{"health":"true"}` or
    /// throws after the health timeout.
    ///
    /// @return a handle to the running etcd node; close it to stop the process
    public static Handle start() {
        Path binary = findBinary().orElseThrow(() ->
            new IllegalStateException(
                "etcd binary not found on $PATH or in /usr/local/bin /opt/homebrew/bin /usr/bin. "
                + "Install via 'brew install etcd' (macOS) or 'apt install etcd-server' (Debian/Ubuntu). "
                + "Use EtcdTestHarness.isAvailable() in test guards to skip cleanly."));

        int clientPort;
        int peerPort;
        try (ServerSocket s1 = new ServerSocket(0); ServerSocket s2 = new ServerSocket(0)) {
            clientPort = s1.getLocalPort();
            peerPort = s2.getLocalPort();
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to allocate ephemeral ports for etcd", e);
        }

        Path dataDir;
        try {
            dataDir = Files.createTempDirectory("etcd-test-" + UUID.randomUUID());
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to create etcd data dir", e);
        }

        String clientUrl = "http://127.0.0.1:" + clientPort;
        String peerUrl = "http://127.0.0.1:" + peerPort;

        ProcessBuilder pb = new ProcessBuilder(
            binary.toString(),
            "--name=test-node",
            "--data-dir=" + dataDir,
            "--listen-client-urls=" + clientUrl,
            "--advertise-client-urls=" + clientUrl,
            "--listen-peer-urls=" + peerUrl,
            "--initial-advertise-peer-urls=" + peerUrl,
            "--initial-cluster=test-node=" + peerUrl,
            "--logger=zap",
            "--log-level=warn");
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);

        Process process;
        try {
            process = pb.start();
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to start etcd at " + binary, e);
        }

        waitForHealth(clientUrl, process);

        Client client = Client.builder()
            .endpoints(clientUrl)
            .build();

        LOG.info("EtcdTestHarness started: pid={} client={} peer={} dataDir={}",
            process.pid(), clientUrl, peerUrl, dataDir);

        return new Handle(process, client, clientUrl, dataDir);
    }

    private static void waitForHealth(final String clientUrl, final Process process) {
        waitForHealth(clientUrl, process, HEALTH_TIMEOUT);
    }

    /// Waits for etcd's `/health` to report `{"health":"true"}`; on a timeout the process is
    /// destroyed.
    ///
    /// @param clientUrl etcd's client URL
    /// @param process the etcd process
    /// @param timeout how long to wait
    /// @throws IllegalStateException if etcd exits or the timeout passes first
    static void waitForHealth(final String clientUrl, final Process process, final Duration timeout) {
        try {
            HttpHealth.await(URI.create(clientUrl + "/health"), process, body -> body.contains("\"health\":\"true\""),
                    timeout, HEALTH_POLL_INTERVAL,
                    () -> "etcd exited with code " + process.exitValue() + " before reporting healthy",
                    () -> "etcd did not report healthy within " + timeout);
        } catch (final RuntimeException e) {
            process.destroy();
            throw e;
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroy();
            throw new IllegalStateException("Interrupted waiting for etcd to report healthy", e);
        }
    }

    /// Active harness instance. Implements [AutoCloseable] for use with
    /// try-with-resources.
    public static final class Handle implements AutoCloseable {

        private final Process process;
        private final Client client;
        private final String clientUrl;
        private final Path dataDir;

        private Handle(final Process processArg, final Client clientArg, final String clientUrlArg,
                       final Path dataDirArg) {
            this.process = processArg;
            this.client = clientArg;
            this.clientUrl = clientUrlArg;
            this.dataDir = dataDirArg;
        }

        /// Returns the jetcd `Client` configured to talk to this harness'
        /// etcd. The handle owns the client; do not close it independently
        /// of [#close()].
        ///
        /// @return the jetcd client bound to this harness' etcd node
        public Client client() {
            return client;
        }

        /// Client URL the etcd is listening on (e.g. `http://127.0.0.1:38291`).
        ///
        /// @return the etcd client URL
        public String clientUrl() {
            return clientUrl;
        }

        /// The OS process id of the running etcd node.
        ///
        /// @return the etcd process pid
        public long pid() {
            return process.pid();
        }

        @Override
        public void close() {
            try {
                client.close();
            } catch (final Exception e) {
                LOG.warn("Error closing jetcd client: {}", e.getMessage());
            }
            if (process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(SIGTERM_GRACE.toMillis(),
                            java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        LOG.warn("etcd pid={} did not exit within {} after SIGTERM; sending SIGKILL",
                            process.pid(), SIGTERM_GRACE);
                        process.destroyForcibly();
                        process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
            deleteDataDir(dataDir);
            LOG.info("EtcdTestHarness stopped: pid={} dataDir={}", process.pid(), dataDir);
        }

        private static void deleteDataDir(final Path dir) {
            if (!Files.exists(dir)) {
                return;
            }
            try (var paths = Files.walk(dir)) {
                paths.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (final IOException e) {
                            LOG.debug("Could not delete {}: {}", p, e.toString());
                        }
                    });
            } catch (final IOException e) {
                LOG.warn("Failed to clean up etcd data dir {}: {}", dir, e.getMessage());
            }
        }
    }
}
