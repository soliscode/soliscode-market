/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.metrics;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/// Verifies [OrchestratorMicrometerBinder] registers the full F-036 §6
/// meter set + that recorded values land on the registry.
class OrchestratorMicrometerBinderTest {

    @Test
    @DisplayName("registers all named meters")
    void registersAllNamedMeters() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        OrchestratorMicrometerBinder.Sources sources = new TestSources();
        new OrchestratorMicrometerBinder(reg, sources);

        assertThat(reg.find("orchestrator.deploys.in_flight").gauge()).isNotNull();
        assertThat(reg.find("orchestrator.deploy.advance.duration_seconds").timer())
            .isNotNull();
        assertThat(reg.find("orchestrator.failovers.completed_total").counter()).isNotNull();
        assertThat(reg.find("orchestrator.failover.duration_seconds").timer()).isNotNull();
        assertThat(reg.find("orchestrator.migrations.in_flight").gauge()).isNotNull();
        assertThat(reg.find("orchestrator.migration.duration_seconds").timer()).isNotNull();
        assertThat(reg.find("orchestrator.coordinator.lease_holder").gauge()).isNotNull();
        assertThat(reg.find("orchestrator.health.failures_total").counter()).isNotNull();
        assertThat(reg.find("orchestrator.circuit_breakers.open").gauge()).isNotNull();
        assertThat(reg.find("orchestrator.etcd.quorum_size").gauge()).isNotNull();
        assertThat(reg.find("orchestrator.audit.write_failures_total").counter()).isNotNull();
    }

    @Test
    @DisplayName("gauges read through to sources")
    void gaugesReadThroughToSources() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        TestSources sources = new TestSources();
        new OrchestratorMicrometerBinder(reg, sources);

        sources.deploysInFlight.set(3);
        sources.migrationsInFlight.set(1);
        sources.coordinatorIsActive.set(1);
        sources.openCircuitBreakers.set(2);
        sources.etcdQuorumSize.set(3);

        assertThat(reg.get("orchestrator.deploys.in_flight").gauge().value()).isEqualTo(3.0);
        assertThat(reg.get("orchestrator.migrations.in_flight").gauge().value()).isEqualTo(1.0);
        assertThat(reg.get("orchestrator.coordinator.lease_holder").gauge().value())
            .isEqualTo(1.0);
        assertThat(reg.get("orchestrator.circuit_breakers.open").gauge().value()).isEqualTo(2.0);
        assertThat(reg.get("orchestrator.etcd.quorum_size").gauge().value()).isEqualTo(3.0);
    }

    @Test
    @DisplayName("counters and timers record")
    void countersAndTimersRecord() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        OrchestratorMicrometerBinder binder = new OrchestratorMicrometerBinder(
            reg, new TestSources());

        binder.recordFailoverCompleted();
        binder.recordFailoverCompleted();
        assertThat(reg.get("orchestrator.failovers.completed_total").counter().count())
            .isEqualTo(2.0);

        binder.recordFailoverDuration(Duration.ofMillis(50));
        assertThat(reg.get("orchestrator.failover.duration_seconds").timer().count())
            .isEqualTo(1);
        assertThat(reg.get("orchestrator.failover.duration_seconds").timer()
            .totalTime(java.util.concurrent.TimeUnit.MILLISECONDS))
            .isCloseTo(50.0, org.assertj.core.data.Offset.offset(5.0));

        binder.recordHealthFailure();
        binder.recordHealthFailure();
        binder.recordHealthFailure();
        assertThat(reg.get("orchestrator.health.failures_total").counter().count())
            .isEqualTo(3.0);

        binder.recordAuditWriteFailure();
        assertThat(reg.get("orchestrator.audit.write_failures_total").counter().count())
            .isEqualTo(1.0);
    }

    /// Test-only sources stub with mutable counts so gauges can be
    /// driven from inside the test.
    static final class TestSources implements OrchestratorMicrometerBinder.Sources {
        final AtomicInteger deploysInFlight = new AtomicInteger();
        final AtomicInteger migrationsInFlight = new AtomicInteger();
        final AtomicInteger coordinatorIsActive = new AtomicInteger();
        final AtomicInteger openCircuitBreakers = new AtomicInteger();
        final AtomicInteger etcdQuorumSize = new AtomicInteger();

        @Override public int deploysInFlight() { return deploysInFlight.get(); }
        @Override public int migrationsInFlight() { return migrationsInFlight.get(); }
        @Override public boolean coordinatorIsActive() { return coordinatorIsActive.get() == 1; }
        @Override public int openCircuitBreakers() { return openCircuitBreakers.get(); }
        @Override public int etcdQuorumSize() { return etcdQuorumSize.get(); }
    }
}
