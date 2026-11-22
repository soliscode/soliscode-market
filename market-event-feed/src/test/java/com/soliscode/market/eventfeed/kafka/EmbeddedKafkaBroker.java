/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.eventfeed.kafka;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.LockSupport;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.common.Uuid;
import org.apache.kafka.common.utils.Time;
import org.apache.kafka.metadata.storage.Formatter;
import org.apache.kafka.server.common.Feature;
import org.apache.kafka.server.common.MetadataVersion;
import org.jspecify.annotations.Nullable;

import kafka.server.KafkaConfig;
import kafka.server.KafkaRaftServer;

/// T-0197: a single-node KRaft Kafka broker (combined broker and controller) inside the test JVM —
/// no Docker, no external install (ADR-037: embedded Kafka is the Kafka output's test broker).
///
/// [#stop] and [#start] take it down and bring it back on the **same port and log directory**, so
/// a test can simulate a broker outage mid-stream: clients see the broker disappear, then return
/// with every record it had acknowledged.
///
/// Thread safety: NOT thread-safe; drive it from the test thread.
public final class EmbeddedKafkaBroker implements AutoCloseable {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(60);

    private final Path logDir;
    private final int port;
    private final int controllerPort;
    private final String clusterId = Uuid.randomUuid().toString();
    private @Nullable KafkaRaftServer server;

    private EmbeddedKafkaBroker(final Path logDirArg, final int portArg) {
        this.logDir = logDirArg;
        this.port = portArg > 0 ? portArg : freePort();
        this.controllerPort = freePort();
    }

    /// Formats a log directory under `dir` and starts the broker.
    ///
    /// @param dir a directory the broker owns (its log directory is created inside)
    /// @return the running broker
    public static EmbeddedKafkaBroker start(final Path dir) {
        return start(dir, 0);
    }

    /// Formats a log directory under `dir` and starts the broker on `port` (0: a free port). Also run
    /// standalone for the admin UI's production-mode browser tests (`admin-ui/e2e/local-kafka.sh`).
    ///
    /// @param dir a directory the broker owns
    /// @param port the client port, or 0 for a free one
    /// @return the running broker
    public static EmbeddedKafkaBroker start(final Path dir, final int port) {
        EmbeddedKafkaBroker broker = new EmbeddedKafkaBroker(dir.resolve("kraft-logs"), port);
        broker.format();
        broker.start();
        return broker;
    }

    /// The `bootstrap.servers` value for clients.
    ///
    /// @return `localhost:<port>`
    public String bootstrapServers() {
        return "localhost:" + port;
    }

    /// Whether the broker is running.
    ///
    /// @return `true` between [#start] and [#stop]
    public boolean isRunning() {
        return server != null;
    }

    /// Starts (or restarts) the broker on its port and log directory, and waits until it serves
    /// metadata requests.
    public void start() {
        if (server != null) {
            return;
        }
        KafkaRaftServer started = new KafkaRaftServer(new KafkaConfig(config(), false), Time.SYSTEM);
        started.startup();
        server = started;
        awaitReady();
    }

    /// Stops the broker; its data stays on disk for [#start].
    public void stop() {
        KafkaRaftServer running = server;
        if (running == null) {
            return;
        }
        server = null;
        running.shutdown();
        running.awaitShutdown();
    }

    @Override
    public void close() {
        stop();
    }

    private Map<String, Object> config() {
        return Map.ofEntries(
                Map.entry("process.roles", "broker,controller"),
                Map.entry("node.id", "1"),
                Map.entry("controller.quorum.voters", "1@localhost:" + controllerPort),
                Map.entry("listeners", "PLAINTEXT://localhost:" + port + ",CONTROLLER://localhost:" + controllerPort),
                Map.entry("advertised.listeners", "PLAINTEXT://localhost:" + port),
                Map.entry("listener.security.protocol.map", "PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT"),
                Map.entry("controller.listener.names", "CONTROLLER"),
                Map.entry("inter.broker.listener.name", "PLAINTEXT"),
                Map.entry("log.dirs", logDir.toString()),
                Map.entry("num.partitions", "1"),
                Map.entry("offsets.topic.replication.factor", "1"),
                Map.entry("offsets.topic.num.partitions", "1"),
                Map.entry("transaction.state.log.replication.factor", "1"),
                Map.entry("transaction.state.log.min.isr", "1"),
                Map.entry("share.coordinator.state.topic.replication.factor", "1"),
                Map.entry("share.coordinator.state.topic.min.isr", "1"),
                Map.entry("group.initial.rebalance.delay.ms", "0"),
                Map.entry("auto.create.topics.enable", "false"),
                Map.entry("log.cleaner.backoff.ms", "100"),
                Map.entry("controlled.shutdown.enable", "false"));
    }

    private void format() {
        try {
            Files.createDirectories(logDir);
            KafkaConfig config = new KafkaConfig(config(), false);
            new Formatter()
                    .setPrintStream(new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8))
                    .setSupportedFeatures(Feature.PRODUCTION_FEATURES)
                    .setNodeId(1)
                    .setClusterId(clusterId)
                    .setControllerListenerName("CONTROLLER")
                    .setMetadataLogDirectory(config.metadataLogDir())
                    .setDirectories(List.of(logDir.toString()))
                    .setReleaseVersion(MetadataVersion.LATEST_PRODUCTION)
                    .run();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        } catch (final Exception e) {
            throw new IllegalStateException("could not format the KRaft log directory " + logDir, e);
        }
    }

    private void awaitReady() {
        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers());
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 2_000);
        props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 2_000);
        long deadline = System.nanoTime() + READY_TIMEOUT.toNanos();
        try (Admin admin = Admin.create(props)) {
            while (true) {
                try {
                    Set<String> names = admin.listTopics().names().get(2, TimeUnit.SECONDS);
                    if (names != null && !admin.describeCluster().nodes().get(2, TimeUnit.SECONDS).isEmpty()) {
                        return;
                    }
                } catch (final ExecutionException | TimeoutException e) {
                    if (System.nanoTime() > deadline) {
                        throw new IllegalStateException("embedded Kafka broker did not become ready", e);
                    }
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
            }
        }
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
