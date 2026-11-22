/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.admin;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.AdminCommandType;
import com.soliscode.market.api.AdminResponse;
import com.soliscode.market.api.AdminResponseStatus;
import com.soliscode.market.transport.admin.AdminTimeoutException;
import com.soliscode.market.transport.admin.AdminTransport;

/// Issues QUERY_SYSTEM_HEALTH to all four target transports in parallel using a fixed thread pool;
/// joins responses into a single JSON payload.
///
/// Thread safety: shared-read — uses a pre-allocated ExecutorService for fan-out;
/// responses are aggregated on the calling thread after all futures complete.
///
/// Lifecycle: ExecutorService created at construction (4 fixed threads named
/// "admin-health-{n}"); shut down when close() is called (destroyMethod).
public class AdminHealthAggregator {

    @SuppressWarnings({"UnusedVariable", "unused"}) // logger reserved for health-aggregation diagnostics
    private static final Logger LOG = LoggerFactory.getLogger(AdminHealthAggregator.class);

    private final AdminTransport[] allTransports;
    private final ExecutorService fanOutPool;
    private final long timeoutMs;

    /// Creates the health aggregator with all target transports.
    ///
    /// @param sequencerTransport transport for the sequencer process
    /// @param sessionTransport transport for the session process
    /// @param matchingTransport transport for the matching process
    /// @param marketDataTransport transport for the market data process
    /// @param timeoutMsArg maximum wait time in milliseconds for each health query
    public AdminHealthAggregator(
            final AdminTransport sequencerTransport,
            final AdminTransport sessionTransport,
            final AdminTransport matchingTransport,
            final AdminTransport marketDataTransport,
            final long timeoutMsArg) {
        this.allTransports = new AdminTransport[]{
            sequencerTransport, sessionTransport, matchingTransport, marketDataTransport
        };
        this.timeoutMs = timeoutMsArg;
        this.fanOutPool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r);
            t.setName("admin-health-" + t.threadId());
            t.setDaemon(true);
            return t;
        });
    }

    /// Sends QUERY_SYSTEM_HEALTH to all target processes in parallel.
    /// Waits up to market.admin.transport.timeout-ms for all responses.
    /// Returns a single AdminResponse whose payload is JSON combining all process statuses.
    ///
    /// @param correlationId the correlationId to embed in the aggregated response
    ///
    /// @return aggregated AdminResponse
    public AdminResponse queryHealth(final long correlationId) {
        SimpleAdminCommand healthCommand = new SimpleAdminCommand(
            AdminCommandType.QUERY_SYSTEM_HEALTH.wireValue(), -1, correlationId);

        @SuppressWarnings("unchecked")
        Future<AdminResponse>[] futures = new Future[allTransports.length];

        for (int i = 0; i < allTransports.length; i++) {
            final AdminTransport transport = allTransports[i];
            futures[i] = fanOutPool.submit(() -> {
                try {
                    return transport.send(healthCommand);
                } catch (final AdminTimeoutException e) {
                    return SimpleAdminResponse.timeout(correlationId, transport.targetName());
                } catch (final Exception e) {
                    return SimpleAdminResponse.error(correlationId, e.getMessage());
                }
            });
        }

        StringBuilder json = new StringBuilder("{");
        String[] names = {"sequencer", "session", "matching", "marketdata"};
        for (int i = 0; i < allTransports.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(names[i]).append("\":");
            try {
                AdminResponse resp = futures[i].get(timeoutMs, TimeUnit.MILLISECONDS);
                json.append("{\"status\":").append(resp.status())
                    .append(",\"seqNo\":").append(resp.sequenceNumber())
                    .append(",\"payload\":\"").append(escapeJson(resp.payload()))
                    .append("\"}");
            } catch (final Exception e) {
                json.append("{\"status\":").append(AdminResponseStatus.TIMEOUT.wireValue())
                    .append(",\"error\":\"").append(escapeJson(e.getMessage())).append("\"}");
            }
        }
        json.append('}');

        return new SimpleAdminResponse(AdminResponseStatus.OK.wireValue(), correlationId, 0, json.toString());
    }

    /// Shuts down the fan-out thread pool. Called as destroyMethod by AdminConfiguration.
    public void close() {
        fanOutPool.shutdown();
        try {
            if (!fanOutPool.awaitTermination(5, TimeUnit.SECONDS)) {
                fanOutPool.shutdownNow();
            }
        } catch (final InterruptedException e) {
            fanOutPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private String escapeJson(final @Nullable String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
