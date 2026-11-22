/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.coordinator;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.orchestrator.agentclient.AgentClient;
import com.soliscode.market.orchestrator.audit.AuditMirror;
import com.soliscode.market.orchestrator.audit.AuditRecord;
import com.soliscode.market.orchestrator.host.HostStateReport;
import com.soliscode.market.orchestrator.host.HostStateStore;

/// Operator-driven host drain (per ADR-027 §planned drain + F-036 §3.5).
///
/// Workflow:
///
///   1. Read the host's current `HostStateReport` from etcd.
///   2. For each supervised process on that host, ask the agent to stop
///      it via the existing agent REST API (SIGTERM-with-grace per Rule AGT-3).
///   3. Emit a `PHASE_TRANSITION` audit record per stop and one summary
///      record on completion.
///
/// **Ordering**: v1 stops processes in the order the agent reports them.
/// A future revision can introduce dependency-aware ordering (e.g.
/// market-data primary first, then matching, then session, then agent),
/// but that requires a per-role topology graph that lives more naturally
/// in the manifest than here.
///
/// **What this does NOT do**:
///
///   - Promote standbys to primaries before stopping their primaries.
///     If the operator drains a host carrying a primary, the loss of
///     the lease triggers the existing `FailoverPolicy`, which runs the
///     T-0081 handoff. The drain just stops processes; the failover
///     machinery handles continuity.
///   - Refuse new deploys targeting the host. Phase 8b can add a
///     "host marked draining" flag in etcd that `DeployDriver.advance`
///     consults; v1 relies on operator discipline.
///
/// Returns a [DrainResult] summarising what was stopped + any failures.
public final class HostDrainer {

    private static final Logger LOG = LoggerFactory.getLogger(HostDrainer.class);

    private final HostStateStore hostStore;
    private final AgentClient agent;
    private final AuditMirror audit;

    /// Creates a host drainer over the host store, agent client, and audit mirror.
    ///
    /// @param hostStoreArg the store supplying each host's supervised-process list
    /// @param agentArg the agent client used to stop processes
    /// @param auditArg the audit mirror that records drain events
    public HostDrainer(final HostStateStore hostStoreArg, final AgentClient agentArg, final AuditMirror auditArg) {
        this.hostStore = hostStoreArg;
        this.agent = agentArg;
        this.audit = auditArg;
    }

    /// Drains all supervised roles from a host, stopping each via its agent.
    ///
    /// @param hostId the host to drain
    /// @param operator the operator initiating the drain
    /// @return the drain result: stopped roles and any failures
    public DrainResult drain(final String hostId, final String operator) {
        Optional<HostStateReport> report = hostStore.read(hostId);
        if (report.isEmpty()) {
            return new DrainResult(hostId, List.of(), List.of(
                "no host-state report for " + hostId + " — host may already be down"));
        }
        List<String> roles = report.get().supervisedProcesses().keySet().stream()
            .sorted()
            .collect(Collectors.toList());

        emitInitiated(hostId, roles, operator);

        List<String> stopped = new java.util.ArrayList<>();
        List<String> failures = new java.util.ArrayList<>();
        for (final String role : roles) {
            try {
                agent.stopProcess(hostId, role);
                stopped.add(role);
            } catch (final RuntimeException e) {
                String msg = role + ": " + e.getMessage();
                failures.add(msg);
                LOG.warn("Drain of {} role {} failed: {}", hostId, role, e.getMessage());
            }
        }
        emitCompleted(hostId, stopped, failures, operator);
        return new DrainResult(hostId, stopped, failures);
    }

    private void emitInitiated(final String hostId, final List<String> roles, final String operator) {
        audit.append(new AuditRecord(
            recordId(),
            AuditRecord.EventType.PHASE_TRANSITION,
            operator,
            Map.of(
                "kind", "host-drain",
                "phase", "INITIATED",
                "hostId", hostId,
                "roleCount", Integer.toString(roles.size())),
            "host drain initiated for " + hostId,
            AuditRecord.Outcome.OK,
            null,
            System.currentTimeMillis()));
    }

    private void emitCompleted(final String hostId, final List<String> stopped,
                                  final List<String> failures, final String operator) {
        AuditRecord.Outcome outcome = failures.isEmpty()
            ? AuditRecord.Outcome.OK
            : AuditRecord.Outcome.FAILED;
        audit.append(new AuditRecord(
            recordId(),
            AuditRecord.EventType.PHASE_TRANSITION,
            operator,
            Map.of(
                "kind", "host-drain",
                "phase", "COMPLETED",
                "hostId", hostId,
                "stoppedCount", Integer.toString(stopped.size()),
                "failureCount", Integer.toString(failures.size())),
            "host drain completed for " + hostId,
            outcome,
            failures.isEmpty() ? null : String.join("; ", failures),
            System.currentTimeMillis()));
    }

    private static String recordId() {
        return System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /// Summary of a drain operation.
    ///
    /// @param hostId the host that was drained
    /// @param stoppedRoles the roles successfully stopped on the host
    /// @param failures human-readable descriptions of roles that failed to stop
    public record DrainResult(String hostId, List<String> stoppedRoles,
                                List<String> failures) {
        /// Defensively copies the stopped-roles and failures lists.
        public DrainResult {
            stoppedRoles = List.copyOf(stoppedRoles);
            failures = List.copyOf(failures);
        }

        /// Returns whether every role was stopped without failure.
        ///
        /// @return `true` if there were no drain failures
        public boolean fullySuccessful() {
            return failures.isEmpty();
        }
    }
}
