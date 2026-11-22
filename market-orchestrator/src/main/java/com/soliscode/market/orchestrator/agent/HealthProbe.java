/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.host.HostStateReport.HealthState;

/// Polls `/actuator/health` on each supervised process per Rule AGT-4.
///
/// State machine per role:
///
///   - Initial: `UNKNOWN`
///   - On poll returning 200 with `"status":"UP"`: `UP`, consecutive
///     failure count reset to 0.
///   - On poll returning anything else (non-200, connection refused,
///     timeout, body without `UP`): increment consecutive-failure
///     counter; when it reaches `failureThreshold` (default 3), state
///     transitions to whatever the body reports (`DOWN` / `OUT_OF_SERVICE`)
///     or to `DOWN` if the body is unparseable.
///
/// The probe does not itself trigger any orchestrator action — it
/// publishes state via [#stateFor(String)] which the agent's reporter
/// reads when assembling a `HostStateReport`. The coordinator decides
/// recovery action based on those reports.
///
/// Thread safety: state is held in a `ConcurrentHashMap`; updates use
/// AtomicReference per role to avoid lost-update races between the
/// poll-loop and the reporter thread.
public final class HealthProbe implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(HealthProbe.class);

    private final HttpClient http;
    private final Duration pollInterval;
    private final int failureThreshold;
    private final Function<String, Integer> actuatorPortFor;
    private final ScheduledExecutorService scheduler;
    private final ConcurrentHashMap<String, AtomicReference<HealthState>> states =
        new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> consecutiveFailures =
        new ConcurrentHashMap<>();

    /// Creates a health probe that polls registered roles' actuator endpoints.
    ///
    /// @param pollIntervalArg the interval between health polls (must be positive)
    /// @param failureThresholdArg consecutive failures before a role is unhealthy (must be >= 1)
    /// @param actuatorPortForArg resolves a role to its actuator port
    public HealthProbe(final Duration pollIntervalArg, final int failureThresholdArg,
                         final Function<String, Integer> actuatorPortForArg) {
        if (pollIntervalArg == null || pollIntervalArg.isNegative() || pollIntervalArg.isZero()) {
            throw new IllegalArgumentException("pollInterval must be positive");
        }
        if (failureThresholdArg < 1) {
            throw new IllegalArgumentException("failureThreshold must be >= 1");
        }
        this.pollInterval = pollIntervalArg;
        this.failureThreshold = failureThresholdArg;
        this.actuatorPortFor = actuatorPortForArg;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(500))
            .build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "health-probe");
            t.setDaemon(true);
            return t;
        });
    }

    /// Registers a role for periodic probing.
    ///
    /// @param role the role to begin probing
    public void register(final String role) {
        states.putIfAbsent(role, new AtomicReference<>(HealthState.UNKNOWN));
        consecutiveFailures.putIfAbsent(role, 0);
    }

    /// Stops probing a role and discards its recorded state.
    ///
    /// @param role the role to stop probing
    public void unregister(final String role) {
        states.remove(role);
        consecutiveFailures.remove(role);
    }

    // The poll loop's future is not kept: pollAll catches its own failures, and close() stops the
    // loop with scheduler.shutdownNow().
    /// Starts the periodic poll loop on the probe's scheduler thread.
    @SuppressWarnings("FutureReturnValueIgnored")
    public void start() {
        scheduler.scheduleAtFixedRate(this::pollAll,
            pollInterval.toMillis(), pollInterval.toMillis(),
            TimeUnit.MILLISECONDS);
    }

    /// Returns the most recently observed health state of a role.
    ///
    /// @param role the role to query
    /// @return the role's last observed health state, or `UNKNOWN` if unregistered
    public HealthState stateFor(final String role) {
        AtomicReference<HealthState> ref = states.get(role);
        HealthState state = ref == null ? null : ref.get();
        return state == null ? HealthState.UNKNOWN : state;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }

    private void pollAll() {
        for (final String role : states.keySet()) {
            try {
                pollOne(role);
            } catch (final RuntimeException e) {
                LOG.warn("health probe iteration for role {} threw: {}", role, e.getMessage());
            }
        }
    }

    private void pollOne(final String role) {
        int port;
        try {
            port = actuatorPortFor.apply(role);
        } catch (final RuntimeException e) {
            // Role not yet running or port unknown — treat as NOT_RUNNING
            updateState(role, HealthState.NOT_RUNNING);
            return;
        }
        URI uri = URI.create("http://127.0.0.1:" + port + "/actuator/health");
        try {
            HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(500))
                    .GET().build(),
                HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body().contains("\"status\":\"UP\"")) {
                AtomicReference<HealthState> ref = states.get(role);
                if (ref != null) {
                    ref.set(HealthState.UP);
                }
                consecutiveFailures.put(role, 0);
                return;
            }
            recordFailure(role, parseStatus(resp.body()));
        } catch (final java.io.IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            recordFailure(role, HealthState.DOWN);
        }
    }

    private void recordFailure(final String role, final HealthState observed) {
        int next = consecutiveFailures.getOrDefault(role, 0) + 1;
        consecutiveFailures.put(role, next);
        if (next >= failureThreshold) {
            updateState(role, observed);
        }
    }

    private void updateState(final String role, final HealthState s) {
        AtomicReference<HealthState> ref = states.get(role);
        if (ref != null) {
            HealthState prior = ref.getAndSet(s);
            if (prior != s) {
                LOG.info("Health state changed: role={} {} → {}", role, prior, s);
            }
        }
    }

    private static HealthState parseStatus(final String body) {
        if (body == null) {
            return HealthState.DOWN;
        }
        if (body.contains("\"status\":\"OUT_OF_SERVICE\"")) {
            return HealthState.OUT_OF_SERVICE;
        }
        if (body.contains("\"status\":\"DOWN\"")) {
            return HealthState.DOWN;
        }
        return HealthState.DOWN;
    }
}
