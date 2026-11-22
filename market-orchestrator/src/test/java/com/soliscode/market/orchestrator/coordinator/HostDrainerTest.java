/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.host.HostStateReport;
import com.soliscode.market.orchestrator.host.HostStateReport.HealthState;
import com.soliscode.market.orchestrator.host.HostStateReport.ProcessReport;
import com.soliscode.market.orchestrator.host.HostStateStore;

import static org.assertj.core.api.Assertions.assertThat;

/// Unit tests for [HostDrainer].
///
/// Tests use a fake [AgentClient] that records `stop` calls and can
/// fail selectively, plus a fake `EtcdHostStateStore` returning a
/// scripted host report. Audit is captured via an in-memory mirror.
class HostDrainerTest {

    @Test
    @DisplayName("drain stops every supervised role")
    void drainStopsEverySupervisedRole() {
        FakeHostStore hosts = new FakeHostStore();
        hosts.put(reportFor("host-1", "session-active", "matching-primary"));
        FakeAgent agent = new FakeAgent();
        InMemoryAuditMirror audit = new InMemoryAuditMirror();
        HostDrainer drainer = new HostDrainer(hosts, agent, audit);

        HostDrainer.DrainResult result = drainer.drain("host-1", "alice");

        assertThat(result.fullySuccessful()).isTrue();
        assertThat(result.stoppedRoles())
            .containsExactlyInAnyOrder("session-active", "matching-primary");
        assertThat(agent.stops).containsExactlyInAnyOrder(
            "host-1:session-active", "host-1:matching-primary");
        assertThat(audit.readAll()).extracting(AuditRecord::eventType)
            .containsOnly(AuditRecord.EventType.PHASE_TRANSITION);
    }

    @Test
    @DisplayName("drain partial failure reports each failure")
    void drainPartialFailureReportsEachFailure() {
        FakeHostStore hosts = new FakeHostStore();
        hosts.put(reportFor("host-1", "session-active", "matching-primary"));
        FakeAgent agent = new FakeAgent();
        agent.failStopFor.add("host-1:matching-primary");
        InMemoryAuditMirror audit = new InMemoryAuditMirror();
        HostDrainer drainer = new HostDrainer(hosts, agent, audit);

        HostDrainer.DrainResult result = drainer.drain("host-1", "alice");

        assertThat(result.fullySuccessful()).isFalse();
        assertThat(result.stoppedRoles()).containsExactly("session-active");
        assertThat(result.failures()).hasSize(1)
            .first().asString().contains("matching-primary");
    }

    @Test
    @DisplayName("drain unknown host returns no op with warning")
    void drainUnknownHostReturnsNoOpWithWarning() {
        FakeHostStore hosts = new FakeHostStore();
        FakeAgent agent = new FakeAgent();
        InMemoryAuditMirror audit = new InMemoryAuditMirror();
        HostDrainer drainer = new HostDrainer(hosts, agent, audit);

        HostDrainer.DrainResult result = drainer.drain("ghost-host", "alice");

        assertThat(result.stoppedRoles()).isEmpty();
        assertThat(result.failures()).isNotEmpty();
        assertThat(agent.stops).isEmpty();
    }

    // ---- fakes ----

    private static HostStateReport reportFor(final String hostId, final String... roles) {
        Map<String, ProcessReport> map = new HashMap<>();
        for (final String role : roles) {
            map.put(role, new ProcessReport(role, 1234L, HealthState.UP,
                Duration.ofMinutes(1).toNanos(), List.of()));
        }
        return new HostStateReport(hostId, "1.0.0", System.nanoTime(),
            map, System.currentTimeMillis());
    }

    /// In-memory HostStateStore for tests.
    private static final class FakeHostStore implements HostStateStore {
        private final Map<String, HostStateReport> reports = new HashMap<>();
        void put(final HostStateReport r) { reports.put(r.hostId(), r); }
        @Override public Optional<HostStateReport> read(final String hostId) {
            return Optional.ofNullable(reports.get(hostId));
        }
        @Override public List<HostStateReport> readAll() {
            return new ArrayList<>(reports.values());
        }
        @Override public void publish(final HostStateReport report) {
            put(report);
        }
    }

    private static final class FakeAgent
            implements com.soliscode.market.orchestrator.agentclient.AgentClient {
        final List<String> stops = Collections.synchronizedList(new ArrayList<>());
        final java.util.Set<String> failStopFor = Collections.synchronizedSet(
            new java.util.HashSet<>());
        private final AtomicLong nextPid = new AtomicLong(20000);

        @Override
        public ProcessLaunchResult startProcess(final String hostId, final String role,
                                                  final List<String> command) {
            return new ProcessLaunchResult(role, nextPid.incrementAndGet(), command);
        }
        @Override
        public boolean stopProcess(final String hostId, final String role) {
            String key = hostId + ":" + role;
            stops.add(key);
            if (failStopFor.contains(key)) {
                throw new AgentCallException("simulated stop failure for " + key);
            }
            return true;
        }
        @Override
        public Optional<ProcessStatusResult> processStatus(final String hostId, final String role) {
            return Optional.empty();
        }
        @Override
        public Optional<HostStateReport> hostReport(final String hostId) {
            return Optional.empty();
        }
        @Override
        public void resetBreaker(final String hostId, final String role) { /* no-op */ }
    }

    private static final class InMemoryAuditMirror implements AuditMirror {
        private final List<AuditRecord> records =
            Collections.synchronizedList(new ArrayList<>());
        @Override public void append(final AuditRecord record) { records.add(record); }
        @Override public List<AuditRecord> readAll() {
            synchronized (records) { return List.copyOf(records); }
        }
    }
}
