/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.audit;

import java.util.Map;

import org.jspecify.annotations.Nullable;

/// Orchestrator audit record per Rule AUD-1/2/3.
///
/// Persisted to (a) the matching command log via the `AUDIT_EVENT` admin
/// command type and (b) the orchestrator's local Chronicle Queue at
/// `/var/lib/market/orchestrator/audit/`. The etcd mirror at
/// `/market/orchestrator/audit-mirror/<timestamp-uuid>` provides
/// cross-process visibility but is **not** the source of truth — that's
/// the matching command log + local CQ pair.
///
/// @param recordId stable id (typically `epochMillis-uuid`)
/// @param eventType operational event category
/// @param operatorOrPolicy identity of the actor — operator name when
///   originating from CLI/REST, policy-component identifier when from a
///   failure detector / load balancer / engine pool manager
/// @param preconditionSnapshot key→value snapshot of preconditions the
///   orchestrator checked before acting (Rule AUD-3)
/// @param actionDescription human-readable description of what was
///   attempted
/// @param outcome final outcome (`OK`, `FAILED`, `ABORTED`)
/// @param errorMessage failure detail when outcome != OK
/// @param atEpochMillis wall-clock timestamp
public record AuditRecord(
    String recordId,
    EventType eventType,
    String operatorOrPolicy,
    Map<String, String> preconditionSnapshot,
    String actionDescription,
    Outcome outcome,
    @Nullable String errorMessage,
    long atEpochMillis
) {
    /// Validates required fields and defensively copies the precondition snapshot.
    public AuditRecord {
        if (recordId == null || recordId.isBlank()) {
            throw new IllegalArgumentException("recordId required");
        }
        if (eventType == null) {
            throw new IllegalArgumentException("eventType required");
        }
        if (operatorOrPolicy == null || operatorOrPolicy.isBlank()) {
            throw new IllegalArgumentException("operatorOrPolicy required");
        }
        if (actionDescription == null || actionDescription.isBlank()) {
            throw new IllegalArgumentException("actionDescription required");
        }
        if (outcome == null) {
            throw new IllegalArgumentException("outcome required");
        }
        preconditionSnapshot = preconditionSnapshot == null
            ? Map.of() : Map.copyOf(preconditionSnapshot);
    }

    /// Operational event categories an audit record can describe.
    public enum EventType {
        /// A deploy was started.
        DEPLOY_STARTED,
        /// A deploy advanced to its next phase.
        DEPLOY_ADVANCED,
        /// A deploy completed successfully.
        DEPLOY_COMPLETED,
        /// A deploy was aborted before completion.
        DEPLOY_ABORTED,
        /// A deploy was rolled back.
        DEPLOY_ROLLED_BACK,
        /// A failover was initiated.
        FAILOVER_INITIATED,
        /// A failover completed.
        FAILOVER_COMPLETED,
        /// An instrument migration was initiated.
        MIGRATION_INITIATED,
        /// An instrument migration completed.
        MIGRATION_COMPLETED,
        /// An instrument migration was aborted.
        MIGRATION_ABORTED,
        /// The kill switch was invoked.
        KILL_SWITCH_INVOKED,
        /// A halt was invoked.
        HALT_INVOKED,
        /// The venue transitioned between lifecycle phases.
        PHASE_TRANSITION,
        /// An end-of-day reset started.
        EOD_RESET_STARTED,
        /// An end-of-day reset completed.
        EOD_RESET_COMPLETED,
        /// The coordinator acquired its leadership lease.
        COORDINATOR_LEASE_ACQUIRED,
        /// The coordinator lost its leadership lease.
        COORDINATOR_LEASE_LOST,
        /// etcd quorum was lost.
        QUORUM_LOST,
        /// etcd quorum was restored.
        QUORUM_RESTORED,
        /// A circuit breaker opened.
        CIRCUIT_OPEN,
        /// The audit pipeline applied backpressure.
        AUDIT_BACKPRESSURE
    }

    /// Final outcome of an audited action.
    public enum Outcome {
        /// The action succeeded.
        OK,
        /// The action failed.
        FAILED,
        /// The action was aborted before completion.
        ABORTED
    }
}
