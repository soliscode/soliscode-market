/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.host.HostStateReport.HealthState;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Unit tests for [HealthProbe]: it polls each role's actuator health endpoint (a local HTTP
/// server here) and reports what it answers.
@Tag("unit")
class HealthProbeTest {

    /// What the actuator answers.
    private record Answer(int status, String body) { }

    private final AtomicReference<Answer> answer = new AtomicReference<>(new Answer(200, "{\"status\":\"UP\"}"));
    private HttpServer server;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/actuator/health", this::handle);
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("the poll interval must be positive and the failure threshold at least one")
    void argumentsAreChecked() {
        assertThatThrownBy(() -> new HealthProbe(null, 1, role -> 1))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("pollInterval must be positive");
        assertThatThrownBy(() -> new HealthProbe(Duration.ZERO, 1, role -> 1))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("pollInterval must be positive");
        assertThatThrownBy(() -> new HealthProbe(Duration.ofMillis(-1), 1, role -> 1))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("pollInterval must be positive");
        assertThatThrownBy(() -> new HealthProbe(Duration.ofMillis(10), 0, role -> 1))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("failureThreshold must be >= 1");
    }

    @Test
    @DisplayName("a role's state follows what its actuator answers")
    void stateFollowsTheActuator() {
        try (HealthProbe probe = new HealthProbe(Duration.ofMillis(10), 1, role -> port)) {
            probe.register("audit");
            assertThat(probe.stateFor("audit")).isEqualTo(HealthState.UNKNOWN);
            probe.start();
            awaitState(probe, "audit", HealthState.UP);

            answer.set(new Answer(503, "{\"status\":\"OUT_OF_SERVICE\"}"));
            awaitState(probe, "audit", HealthState.OUT_OF_SERVICE);

            answer.set(new Answer(200, "{\"status\":\"UP\"}"));
            awaitState(probe, "audit", HealthState.UP);

            answer.set(new Answer(503, "{\"status\":\"DOWN\"}"));
            awaitState(probe, "audit", HealthState.DOWN);

            answer.set(new Answer(200, "{\"status\":\"UP\"}"));
            awaitState(probe, "audit", HealthState.UP);
            answer.set(new Answer(200, "{\"status\":\"STARTING\"}"));
            awaitState(probe, "audit", HealthState.DOWN);
        }
    }

    @Test
    @DisplayName("a role with no known port is not running, and one whose actuator does not answer is down")
    void unknownPortAndUnreachableActuator() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        try (HealthProbe probe = new HealthProbe(Duration.ofMillis(10), 1, role -> {
            if ("unknown".equals(role)) {
                throw new IllegalArgumentException("No actuator port configured for role " + role);
            }
            return closedPort;
        })) {
            probe.register("unknown");
            probe.register("gone");
            probe.start();
            awaitState(probe, "unknown", HealthState.NOT_RUNNING);
            awaitState(probe, "gone", HealthState.DOWN);
            probe.unregister("gone");
            assertThat(probe.stateFor("gone")).isEqualTo(HealthState.UNKNOWN);
        }
    }

    @Test
    @DisplayName("a failure changes the state only once the threshold is reached")
    void failuresBelowTheThresholdKeepTheState() {
        answer.set(new Answer(503, "{\"status\":\"DOWN\"}"));
        try (HealthProbe probe = new HealthProbe(Duration.ofMillis(10), 1_000_000, role -> port)) {
            probe.register("audit");
            probe.start();
            LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
            assertThat(probe.stateFor("audit")).isEqualTo(HealthState.UNKNOWN);
        }
    }

    private static void awaitState(final HealthProbe probe, final String role, final HealthState expected) {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (probe.stateFor(role) != expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(role + " never reached " + expected + "; is " + probe.stateFor(role));
            }
            LockSupport.parkNanos(Duration.ofMillis(5).toNanos());
        }
    }

    private void handle(final HttpExchange exchange) throws IOException {
        Answer a = answer.get();
        byte[] bytes = a.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(a.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
