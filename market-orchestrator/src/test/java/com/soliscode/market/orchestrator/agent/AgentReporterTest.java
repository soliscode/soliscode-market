/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.time.Duration;
import java.util.List;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.orchestrator.etcd.EtcdHostStateStore;
import com.soliscode.market.orchestrator.etcd.EtcdStoreException;
import com.soliscode.market.orchestrator.host.HostStateReport;
import com.soliscode.market.orchestrator.host.HostStateReport.HealthState;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/// Unit tests for [AgentReporter]'s host report and its publication, and for the agent's actuator
/// port mapping ([OrchestratorAgentApplication#actuatorPortFor]).
@Tag("unit")
class AgentReporterTest {

    private final ProcessSupervisor supervisor = new ProcessSupervisor(Duration.ofSeconds(2),
        () -> new CircuitBreaker(3, Duration.ofMinutes(5)), (role, event) -> { });
    private final HealthProbe probe = new HealthProbe(Duration.ofMinutes(1), 1, role -> 1);
    private final EtcdHostStateStore store = mock(EtcdHostStateStore.class);

    @AfterEach
    void tearDown() {
        for (final SupervisedProcess process : supervisor.all()) {
            supervisor.stop(process.role());
        }
        probe.close();
    }

    @Test
    @DisplayName("the report interval must be positive")
    void reportIntervalMustBePositive() {
        for (final Duration bad : new Duration[] {null, Duration.ZERO, Duration.ofSeconds(-1)}) {
            assertThatThrownBy(() -> new AgentReporter("h1", "1.0", supervisor, probe, store, bad))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("reportInterval must be positive");
        }
    }

    @Test
    @DisplayName("a running process is reported with its health and uptime, a stopped one as not running")
    void reportDescribesEachProcess() {
        SupervisedProcess running = supervisor.start("audit", List.of("sh", "-c", "sleep 30"));
        supervisor.start("rfq-active", List.of("sh", "-c", "sleep 30"));
        supervisor.stop("rfq-active");
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (supervisor.get("rfq-active").orElseThrow().pid() != -1L && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        probe.register("audit");

        try (AgentReporter reporter = new AgentReporter("h1", "1.0", supervisor, probe, store,
                Duration.ofMinutes(1))) {
            HostStateReport report = reporter.currentReport();
            assertThat(report.hostId()).isEqualTo("h1");
            assertThat(report.agentVersion()).isEqualTo("1.0");
            HostStateReport.ProcessReport audit = report.supervisedProcesses().get("audit");
            assertThat(audit.pid()).isEqualTo(running.pid());
            assertThat(audit.healthState()).isEqualTo(HealthState.UNKNOWN);
            assertThat(audit.uptimeNs()).isPositive();
            HostStateReport.ProcessReport rfq = report.supervisedProcesses().get("rfq-active");
            assertThat(rfq.healthState()).isEqualTo(HealthState.NOT_RUNNING);
            assertThat(rfq.uptimeNs()).isZero();
            assertThat(rfq.pid()).isEqualTo(-1L);
        }
    }

    @Test
    @DisplayName("each report is published, and a failed publication is not thrown")
    void reportsArePublished() {
        try (AgentReporter reporter = new AgentReporter("h1", "1.0", supervisor, probe, store,
                Duration.ofMinutes(1))) {
            reporter.publishOnce();
            ArgumentCaptor<HostStateReport> published = ArgumentCaptor.forClass(HostStateReport.class);
            verify(store).publish(published.capture());
            assertThat(published.getValue().hostId()).isEqualTo("h1");

            doThrow(new EtcdStoreException("failed publishing host report", new IllegalStateException("down")))
                .when(store).publish(any());
            reporter.publishOnce();
            verify(store, times(2)).publish(any());
        }
    }

    @Test
    @DisplayName("the actuator ports are read from role:port entries, and an unknown role is refused")
    void actuatorPortsAreMapped() {
        Function<String, Integer> ports = new OrchestratorAgentApplication()
            .actuatorPortFor(" audit : 8081,rfq-active:8082,malformed,x:1:2");
        assertThat(ports.apply("audit")).isEqualTo(8081);
        assertThat(ports.apply("rfq-active")).isEqualTo(8082);
        assertThatThrownBy(() -> ports.apply("malformed"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("No actuator port configured for role malformed "
                + "(set market.orchestrator.agent.actuator-ports)");
        assertThatThrownBy(() -> new OrchestratorAgentApplication().actuatorPortFor("").apply("audit"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OrchestratorAgentApplication().actuatorPortFor(null).apply("audit"))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
