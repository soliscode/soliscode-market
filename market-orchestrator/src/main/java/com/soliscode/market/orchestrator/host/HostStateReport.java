/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.host;

import java.util.List;
import java.util.Map;

/// Snapshot a per-host orchestrator-agent publishes to etcd at
/// `/market/orchestrator/hosts/<hostId>` so the coordinator can observe
/// the host's state.
///
/// Per Rule AGT-5 the agent publishes at least once per
/// `agent-report-interval-seconds` (default 2 s). The etcd key has a
/// TTL of `2 ×` that interval; agent missing reports → key expires →
/// coordinator detects host loss.
///
/// @param hostId stable host identifier
/// @param agentVersion the agent's own version string (for deploy
///   tracking)
/// @param agentStartedAtNs `System.nanoTime()` when the agent started
///   (zero if not reported)
/// @param supervisedProcesses each supervised role and its current state
/// @param lastReportAtEpochMillis wall-clock time the agent emitted this
///   report (for staleness diagnostics; not the trust source — etcd's
///   own modRevision is)
public record HostStateReport(
    String hostId,
    String agentVersion,
    long agentStartedAtNs,
    Map<String, ProcessReport> supervisedProcesses,
    long lastReportAtEpochMillis
) {
    /// Validates required fields and defensively copies the process map.
    public HostStateReport {
        if (hostId == null || hostId.isBlank()) {
            throw new IllegalArgumentException("hostId required");
        }
        if (agentVersion == null) {
            throw new IllegalArgumentException("agentVersion required");
        }
        if (supervisedProcesses == null) {
            throw new IllegalArgumentException("supervisedProcesses required (may be empty)");
        }
        supervisedProcesses = Map.copyOf(supervisedProcesses);
    }

    /// Per-process state inside a [HostStateReport].
    ///
    /// @param role the role (per `RoleSpec`)
    /// @param pid OS PID; -1 when not running
    /// @param healthState last `/actuator/health` outcome
    /// @param uptimeNs nanoseconds since this process started; 0 if not running
    /// @param recentRestarts list of restart timestamps (epoch millis) within
    ///   the circuit-breaker window — for AGT-2 enforcement
    public record ProcessReport(
        String role,
        long pid,
        HealthState healthState,
        long uptimeNs,
        List<Long> recentRestarts
    ) {
        /// Validates the role and health state and defensively copies restarts.
        public ProcessReport {
            if (role == null) {
                throw new IllegalArgumentException("role required");
            }
            if (healthState == null) {
                throw new IllegalArgumentException("healthState required");
            }
            recentRestarts = recentRestarts == null ? List.of() : List.copyOf(recentRestarts);
        }
    }

    /// Health state of a supervised process.
    public enum HealthState {
        /// The process reported healthy.
        UP,
        /// The process reported out of service.
        OUT_OF_SERVICE,
        /// The process reported down.
        DOWN,
        /// The process's health is not yet known.
        UNKNOWN,
        /// The process is not running.
        NOT_RUNNING
    }
}
