/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.metrics;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/// Registers the orchestrator's own Micrometer meters per F-036 design
/// §6.
///
/// **Meter set**:
///
/// | Meter | Type | Tags | Description |
/// |---|---|---|---|
/// | `orchestrator.deploys.in_flight` | Gauge | — | Count of in-flight deploys |
/// | `orchestrator.deploy.advance.duration_seconds` | Timer | — | Per-process advance duration |
/// | `orchestrator.failovers.completed_total` | Counter | `shard`, `reason` | Failover completions |
/// | `orchestrator.failover.duration_seconds` | Timer | `shard` | End-to-end failover duration |
/// | `orchestrator.migrations.in_flight` | Gauge | — | Count of in-flight migrations |
/// | `orchestrator.migration.duration_seconds` | Timer | `phase` | Per-instrument migration phase duration |
/// | `orchestrator.coordinator.lease_holder` | Gauge | — | 1 if this instance holds the coordinator lease |
/// | `orchestrator.agent.supervised_processes` | Gauge | `host` | Per-host supervised JVM count |
/// | `orchestrator.health.failures_total` | Counter | `role` | Health-probe failures by role |
/// | `orchestrator.circuit_breakers.open` | Gauge | — | Count of open circuit-breakers |
/// | `orchestrator.etcd.quorum_size` | Gauge | — | Current etcd quorum size as observed |
/// | `orchestrator.audit.write_failures_total` | Counter | `sink` | Audit dual-write failures by
///   sink (`matching-log` / `local-cq` / `etcd-mirror`) |
///
/// Binds at construction. Production wires this as a `@Bean` in
/// `OrchestratorCoordinatorApplication` + `OrchestratorAgentApplication`.
public final class OrchestratorMicrometerBinder {

    private final MeterRegistry registry;

    // Counters / timers held as fields for callers to record into.
    private final Counter failoversCompletedTotal;
    private final Timer failoverDurationSeconds;
    private final Timer deployAdvanceDurationSeconds;
    private final Timer migrationDurationSeconds;
    private final Counter healthFailuresTotal;
    private final Counter auditWriteFailuresTotal;

    /// Registers the orchestrator's meters against the given registry.
    ///
    /// @param registryArg the Micrometer registry to bind meters into
    /// @param sources the live-state providers the gauges consult
    public OrchestratorMicrometerBinder(final MeterRegistry registryArg, final Sources sources) {
        this.registry = registryArg;

        // Gauges — driven by lambdas that consult live orchestrator state.
        Gauge.builder("orchestrator.deploys.in_flight", sources, Sources::deploysInFlight)
            .description("Count of in-flight deploys")
            .register(registryArg);
        Gauge.builder("orchestrator.migrations.in_flight", sources, Sources::migrationsInFlight)
            .description("Count of in-flight instrument migrations")
            .register(registryArg);
        Gauge.builder("orchestrator.coordinator.lease_holder", sources,
                (ToDoubleFunction<Sources>) s -> s.coordinatorIsActive() ? 1.0 : 0.0)
            .description("1 if this instance currently holds the coordinator lease, else 0")
            .register(registryArg);
        Gauge.builder("orchestrator.circuit_breakers.open", sources, Sources::openCircuitBreakers)
            .description("Count of currently-open circuit breakers across all supervised roles")
            .register(registryArg);
        Gauge.builder("orchestrator.etcd.quorum_size", sources, Sources::etcdQuorumSize)
            .description("Current etcd quorum size as observed by the coordinator")
            .register(registryArg);

        // Counters
        this.failoversCompletedTotal = Counter.builder("orchestrator.failovers.completed_total")
            .description("Total completed failovers")
            .register(registryArg);
        this.healthFailuresTotal = Counter.builder("orchestrator.health.failures_total")
            .description("Health-probe failures observed by the agent")
            .register(registryArg);
        this.auditWriteFailuresTotal = Counter.builder("orchestrator.audit.write_failures_total")
            .description("Audit dual-write failures by sink (matching-log / local-cq / etcd-mirror)")
            .register(registryArg);

        // Timers
        this.failoverDurationSeconds = Timer.builder("orchestrator.failover.duration_seconds")
            .description("End-to-end failover duration")
            .register(registryArg);
        this.deployAdvanceDurationSeconds = Timer.builder("orchestrator.deploy.advance.duration_seconds")
            .description("Per-process advance duration during a rolling deploy")
            .register(registryArg);
        this.migrationDurationSeconds = Timer.builder("orchestrator.migration.duration_seconds")
            .description("Per-instrument migration phase duration")
            .register(registryArg);
    }

    /// Returns the registry the meters are bound into.
    ///
    /// @return the Micrometer registry
    public MeterRegistry registry() { return registry; }

    /// Records that a failover completed.
    public void recordFailoverCompleted() {
        failoversCompletedTotal.increment();
    }

    /// Records the end-to-end duration of a failover.
    ///
    /// @param d the failover duration
    public void recordFailoverDuration(final Duration d) {
        failoverDurationSeconds.record(d.toNanos(), TimeUnit.NANOSECONDS);
    }

    /// Records the duration of a single deploy-step advance.
    ///
    /// @param d the advance duration
    public void recordDeployAdvanceDuration(final Duration d) {
        deployAdvanceDurationSeconds.record(d.toNanos(), TimeUnit.NANOSECONDS);
    }

    /// Records the duration of a migration phase.
    ///
    /// @param d the migration phase duration
    public void recordMigrationDuration(final Duration d) {
        migrationDurationSeconds.record(d.toNanos(), TimeUnit.NANOSECONDS);
    }

    /// Records a single health-probe failure.
    public void recordHealthFailure() {
        healthFailuresTotal.increment();
    }

    /// Records a single audit dual-write failure.
    public void recordAuditWriteFailure() {
        auditWriteFailuresTotal.increment();
    }

    /// Live-state providers consulted by the gauges. Implementations are
    /// typically thin wrappers around `InstrumentMigrator`,
    /// `DeployDriver`, `CoordinatorLeaseManager`, etc.
    public interface Sources {
        /// Returns the number of in-flight deploys.
        ///
        /// @return the count of in-flight deploys
        int deploysInFlight();

        /// Returns the number of in-flight instrument migrations.
        ///
        /// @return the count of in-flight migrations
        int migrationsInFlight();

        /// Returns whether this instance holds the coordinator lease.
        ///
        /// @return `true` if this instance is the active coordinator
        boolean coordinatorIsActive();

        /// Returns the number of currently-open circuit breakers.
        ///
        /// @return the count of open circuit breakers
        int openCircuitBreakers();

        /// Returns the currently-observed etcd quorum size.
        ///
        /// @return the observed etcd quorum size
        int etcdQuorumSize();
    }
}
