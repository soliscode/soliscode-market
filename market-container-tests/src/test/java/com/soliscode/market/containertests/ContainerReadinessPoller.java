/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.containertests;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/// Stateless HTTP utility that polls Spring Actuator endpoints over a retry loop.
/// All methods block the calling thread until the condition is satisfied or the
/// timeout elapses, at which point they throw {@link AssertionError}.
public final class ContainerReadinessPoller {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);

    private ContainerReadinessPoller() {}

    /// Polls {@code GET http://{host}:{port}/actuator/health} in a loop until the
    /// named component reports {@code "UP"}, or throws {@link AssertionError} if
    /// the timeout elapses.
    ///
    /// @param host          container mapped host (usually "localhost")
    /// @param port          mapped management port
    /// @param componentName health component name to check (e.g. "relayReadiness")
    /// @param timeout       maximum wait duration
    /// @param logSupplier   called on timeout to supply diagnostic log text
    public static void awaitComponentUp(final String host, final int port, final String componentName,
                                        final Duration timeout, final Supplier<String> logSupplier) {
        String url = "http://" + host + ":" + port + "/actuator/health";
        long deadline = System.currentTimeMillis() + timeout.toMillis();

        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .GET()
                        .timeout(Duration.ofSeconds(2))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200 || resp.statusCode() == 503) {
                    JsonNode root = MAPPER.readTree(resp.body());
                    JsonNode components = root.path("components");
                    JsonNode component = components.path(componentName);
                    if (!component.isMissingNode()) {
                        String status = component.path("status").asString("");
                        if ("UP".equals(status)) {
                            return;
                        }
                    }
                }
            } catch (final Exception e) {
                // container not yet reachable — keep polling
            }
            sleepUninterruptibly(POLL_INTERVAL);
        }

        String logs = logSupplier != null ? logSupplier.get() : "(no logs)";
        throw new AssertionError(
                "Component '" + componentName + "' at " + url
                + " did not report UP within " + timeout + "\n" + logs);
    }

    /// Polls {@code GET http://{host}:{port}/actuator/metrics/{metricName}} in a
    /// loop until the metric's {@code VALUE} measurement is &lt;= {@code threshold},
    /// or throws {@link AssertionError} if the timeout elapses.
    ///
    /// @param host        container mapped host (usually "localhost")
    /// @param port        mapped management port
    /// @param metricName  Micrometer metric name (e.g. "matching.standby.lag")
    /// @param threshold   maximum acceptable value (inclusive)
    /// @param timeout     maximum wait duration
    /// @param logSupplier called on timeout to supply diagnostic log text
    public static void awaitMetricBelow(final String host, final int port, final String metricName,
                                        final long threshold, final Duration timeout,
                                        final Supplier<String> logSupplier) {
        String url = "http://" + host + ":" + port + "/actuator/metrics/" + metricName;
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        long lastValue = Long.MAX_VALUE;

        while (System.currentTimeMillis() < deadline) {
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                        .GET()
                        .timeout(Duration.ofSeconds(2))
                        .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    lastValue = extractMetricValue(resp.body());
                    if (lastValue <= threshold) {
                        return;
                    }
                }
            } catch (final Exception e) {
                // metric not yet available — keep polling
            }
            sleepUninterruptibly(POLL_INTERVAL);
        }

        String logs = logSupplier != null ? logSupplier.get() : "(no logs)";
        throw new AssertionError(
                "Metric '" + metricName + "' at " + url
                + " did not drop to <= " + threshold + " within " + timeout
                + " (last value=" + lastValue + ")\n" + logs);
    }

    /// Parses the Micrometer JSON response and extracts the VALUE measurement.
    /// Expected format: {@code {"measurements":[{"statistic":"VALUE","value":N},...]}}.
    ///
    /// @param json the response body JSON
    /// @return the VALUE measurement as a long (truncated)
    static long extractMetricValue(final String json) throws IOException {
        JsonNode root = MAPPER.readTree(json);
        JsonNode measurements = root.path("measurements");
        for (final JsonNode measurement : measurements) {
            if ("VALUE".equals(measurement.path("statistic").asString())) {
                return (long) measurement.path("value").asDouble();
            }
        }
        throw new IllegalArgumentException("No VALUE measurement in: " + json);
    }

    private static void sleepUninterruptibly(final Duration duration) {
        LockSupport.parkNanos(duration.toNanos());
    }
}
