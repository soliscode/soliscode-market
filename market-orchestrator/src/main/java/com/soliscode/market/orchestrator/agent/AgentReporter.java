/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.etcd.EtcdHostStateStore;
import com.soliscode.market.orchestrator.host.HostStateReport;
import com.soliscode.market.orchestrator.host.HostStateReport.HealthState;
import com.soliscode.market.orchestrator.host.HostStateReport.ProcessReport;

/// Aggregates [ProcessSupervisor] + [HealthProbe] state into
/// [HostStateReport] snapshots and publishes them to
/// [EtcdHostStateStore] at the configured cadence per Rule AGT-5.
///
/// Publishes use the store's TTL'd put — if the agent stops emitting,
/// the host's etcd entry expires and the coordinator detects host loss.
public final class AgentReporter implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(AgentReporter.class);

    private final String hostId;
    private final String agentVersion;
    private final long agentStartedAtNs;
    private final ProcessSupervisor supervisor;
    private final HealthProbe healthProbe;
    private final EtcdHostStateStore store;
    private final Duration reportInterval;
    private final ScheduledExecutorService scheduler;
    private volatile @Nullable ScheduledFuture<?> publishLoop;

    /// Creates a reporter that periodically publishes this host's state.
    ///
    /// @param hostIdArg the host's stable identity
    /// @param agentVersionArg the agent build version
    /// @param supervisorArg the supervisor whose processes are reported
    /// @param healthProbeArg the probe supplying per-role health state
    /// @param storeArg the etcd store self-reports are published to
    /// @param reportIntervalArg the interval between reports (must be positive)
    public AgentReporter(final String hostIdArg,
                          final String agentVersionArg,
                          final ProcessSupervisor supervisorArg,
                          final HealthProbe healthProbeArg,
                          final EtcdHostStateStore storeArg,
                          final Duration reportIntervalArg) {
        if (reportIntervalArg == null || reportIntervalArg.isNegative() || reportIntervalArg.isZero()) {
            throw new IllegalArgumentException("reportInterval must be positive");
        }
        this.hostId = hostIdArg;
        this.agentVersion = agentVersionArg;
        this.agentStartedAtNs = System.nanoTime();
        this.supervisor = supervisorArg;
        this.healthProbe = healthProbeArg;
        this.store = storeArg;
        this.reportInterval = reportIntervalArg;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agent-reporter-" + hostIdArg);
            t.setDaemon(true);
            return t;
        });
    }

    /// Starts the periodic publish loop on the reporter's scheduler thread.
    public void start() {
        // The loop runs until close() shuts the scheduler down; publishOnce catches its own failures,
        // so the future has nothing to report, and is kept only so that close() can cancel it.
        publishLoop = scheduler.scheduleAtFixedRate(this::publishOnce,
            0, reportInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    void publishOnce() {
        try {
            store.publish(currentReport());
        } catch (final RuntimeException e) {
            LOG.warn("Failed to publish host report: {}", e.getMessage());
        }
    }

    /// Builds the current snapshot. Exposed for tests.
    ///
    /// @return a fresh `HostStateReport` describing the host and its processes
    public HostStateReport currentReport() {
        Map<String, ProcessReport> per = new HashMap<>();
        long now = System.nanoTime();
        for (final SupervisedProcess sp : supervisor.all()) {
            HealthState health = healthProbe.stateFor(sp.role());
            long uptime = sp.isRunning() && sp.startedAtNs() > 0
                ? now - sp.startedAtNs() : 0L;
            per.put(sp.role(), new ProcessReport(
                sp.role(),
                sp.pid(),
                sp.isRunning() ? health : HealthState.NOT_RUNNING,
                uptime,
                // recentRestarts: agent v1 keeps this empty; circuit-breaker history is exposed
                // separately.
                List.of()
            ));
        }
        return new HostStateReport(hostId, agentVersion, agentStartedAtNs, per,
            System.currentTimeMillis());
    }

    @Override
    public void close() {
        ScheduledFuture<?> loop = publishLoop;
        if (loop != null) {
            loop.cancel(false);
        }
        scheduler.shutdownNow();
    }
}
