/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.soliscode.market.orchestrator.host.HostStateReport;

/// REST API exposed by the per-host agent (Rule AGT-?) on each host.
///
/// Endpoints — consumed by the coordinator's `AgentClient`:
///
/// | Path | Verb | Purpose |
/// |---|---|---|
/// | `/agent/v1/health` | GET | Agent's own health (the agent reports its own up/down via this;
///   the coordinator polls it like any other process) |
/// | `/agent/v1/processes/{role}/start` | POST | Start the process for the given role |
/// | `/agent/v1/processes/{role}/stop` | POST | Stop the process (SIGTERM-with-escalation) |
/// | `/agent/v1/processes/{role}/status` | GET | Report current state of the role's process |
/// | `/agent/v1/processes/{role}/breaker/reset` | POST | Reset the circuit breaker (Rule AGT-2 force-restart hook) |
/// | `/agent/v1/host-report` | GET | Current `HostStateReport` snapshot |
///
/// Authentication: v1 uses a shared bearer token configured per host
/// (`market.orchestrator.agent.auth-token`). Production hardens to mTLS
/// between coordinator and agent — deferred to ops hardening phase
/// (F-036 §8 Phase 8). No anonymous access is permitted.
@RestController
@RequestMapping("/agent/v1")
public final class AgentRestApi {

    private final ProcessSupervisor supervisor;
    private final AgentReporter reporter;

    /// Creates the REST API over the given process supervisor and reporter.
    ///
    /// @param supervisorArg the supervisor managing this host's processes
    /// @param reporterArg the reporter producing host state snapshots
    public AgentRestApi(final ProcessSupervisor supervisorArg, final AgentReporter reporterArg) {
        this.supervisor = supervisorArg;
        this.reporter = reporterArg;
    }

    /// Reports the agent's own health and supervised-process count.
    ///
    /// @return a status map with `status` and `supervisedProcesses` entries
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
            "status", "UP",
            "supervisedProcesses", supervisor.all().size());
    }

    /// Starts the process for the given role with the supplied command.
    ///
    /// @param role the role to start
    /// @param body the start request carrying the process command line
    /// @return 200 with the launched role, PID and command, 409 if already
    ///     running, or 500 on launch failure
    @PostMapping("/processes/{role}/start")
    public ResponseEntity<Map<String, Object>> start(
            final @PathVariable String role,
            final @RequestBody StartRequest body) {
        try {
            SupervisedProcess sp = supervisor.start(role, body.command());
            return ResponseEntity.ok(Map.of(
                "role", role,
                "pid", sp.pid(),
                "command", sp.command()));
        } catch (final IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", e.getMessage()));
        } catch (final RuntimeException e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        }
    }

    /// Stops the process for the given role, using SIGTERM-with-escalation.
    ///
    /// @param role the role to stop
    /// @return 200 with the role and whether the stop was graceful
    @PostMapping("/processes/{role}/stop")
    public ResponseEntity<Map<String, Object>> stop(final @PathVariable String role) {
        boolean graceful = supervisor.stop(role);
        return ResponseEntity.ok(Map.of(
            "role", role,
            "graceful", graceful));
    }

    /// Reports the current state of the role's supervised process.
    ///
    /// @param role the role to query
    /// @return 200 with the process state, or 404 if no process is supervised
    ///     for the role
    @GetMapping("/processes/{role}/status")
    public ResponseEntity<Map<String, Object>> status(final @PathVariable String role) {
        Optional<SupervisedProcess> sp = supervisor.get(role);
        if (sp.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error",
                "no supervised process for role " + role));
        }
        SupervisedProcess s = sp.get();
        boolean breakerOpen = supervisor.breaker(role).map(b -> b.isOpen()).orElse(false);
        return ResponseEntity.ok(Map.of(
            "role", role,
            "running", s.isRunning(),
            "ready", s.isReady(),
            "pid", s.pid(),
            "startedAtNs", s.startedAtNs(),
            "lastExitCode", s.lastExitCode().orElse(-1),
            "circuitBreakerOpen", breakerOpen));
    }

    /// Resets the circuit breaker for the role (Rule AGT-2 force-restart hook).
    ///
    /// @param role the role whose circuit breaker should be reset
    /// @return 200 with the role and a `breakerReset` confirmation flag
    @PostMapping("/processes/{role}/breaker/reset")
    public ResponseEntity<Map<String, Object>> resetBreaker(final @PathVariable String role) {
        supervisor.resetBreaker(role);
        return ResponseEntity.ok(Map.of("role", role, "breakerReset", true));
    }

    /// Returns the current host state snapshot.
    ///
    /// @return the current `HostStateReport`
    @GetMapping("/host-report")
    public HostStateReport hostReport() {
        return reporter.currentReport();
    }

    /// Request body for `POST /processes/{role}/start`.
    ///
    /// @param command the process command line, as argv tokens (non-empty)
    public record StartRequest(List<String> command) {
        /// Validates that the command is non-empty.
        public StartRequest {
            if (command == null || command.isEmpty()) {
                throw new IllegalArgumentException("command must be non-empty");
            }
        }
    }
}
