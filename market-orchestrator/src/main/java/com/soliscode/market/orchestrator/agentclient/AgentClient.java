/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agentclient;

import java.util.List;
import java.util.Optional;

import com.soliscode.market.orchestrator.host.HostStateReport;

/// Coordinator-side HTTP client interface for the per-host agent's
/// REST API (`AgentRestApi` from Phase 2).
///
/// Two implementations:
///
///   - `HttpAgentClient` — real `java.net.http.HttpClient` wrapper used
///     in production. Connects via `http://<hostAddress>:<agent-port>/agent/v1/...`
///     with a shared bearer token for v1 auth.
///   - `FakeAgentClient` — test substitute (in `src/test/java`); records
///     calls and returns scripted responses.
///
/// All methods throw [AgentCallException] on network failure or non-2xx
/// response from the agent. The {@code DeployDriver} catches and surfaces these
/// via the deploy step's `errorMessage` field.
public interface AgentClient {

    /// Asks the agent on `hostId` to start the named role with the given
    /// command. Returns the agent's `start` response: PID + reported status.
    ///
    /// @param hostId the host whose agent should launch the process
    /// @param role the role name to start on that host
    /// @param command the process command line, as argv tokens
    /// @return the agent's launch result: reported PID and command
    ProcessLaunchResult startProcess(String hostId, String role, List<String> command);

    /// Asks the agent on `hostId` to stop the named role. The agent
    /// performs SIGTERM-with-grace per Rule AGT-3; returns whether the
    /// stop was graceful (true) or escalated to SIGKILL (false).
    ///
    /// @param hostId the host whose agent owns the process
    /// @param role the role name to stop on that host
    /// @return `true` if the process exited gracefully on SIGTERM,
    ///     `false` if the agent had to escalate to SIGKILL
    boolean stopProcess(String hostId, String role);

    /// Returns the current status of `role` on `hostId`, or empty if the
    /// agent has no record for that role.
    ///
    /// @param hostId the host whose agent owns the process
    /// @param role the role name to query
    /// @return the role's current status, or empty if the agent has no
    ///     record for that role
    Optional<ProcessStatusResult> processStatus(String hostId, String role);

    /// Returns the host's most recent self-report.
    ///
    /// @param hostId the host whose latest self-report is requested
    /// @return the host's most recent self-report, or empty if none is known
    Optional<HostStateReport> hostReport(String hostId);

    /// Asks the agent to reset a circuit breaker (operator-initiated
    /// force-restart per Rule AGT-2).
    ///
    /// @param hostId the host whose agent owns the process
    /// @param role the role name whose circuit breaker should be reset
    void resetBreaker(String hostId, String role);

    /// Outcome of a `start` call.
    ///
    /// @param role the role that was started
    /// @param pid the launched process id reported by the agent
    /// @param command the argv tokens the agent used to launch the process
    record ProcessLaunchResult(String role, long pid, List<String> command) { }

    /// Outcome of a `status` call.
    ///
    /// @param role the role this status describes
    /// @param running whether the process is currently running
    /// @param pid the process id, or 0 if not running
    /// @param startedAtNs the process start time in nanoseconds since the epoch
    /// @param lastExitCode the most recent exit code, or 0 if never exited
    /// @param circuitBreakerOpen whether the agent's circuit breaker is open
    /// @param ready whether the process is ready for traffic (T-0092): running and, if it declares a
    ///     readiness file, having written it
    ///     for this role
    record ProcessStatusResult(
        String role,
        boolean running,
        long pid,
        long startedAtNs,
        int lastExitCode,
        boolean circuitBreakerOpen,
        boolean ready
    ) {
        /// A status with readiness equal to running, for a process that declares no readiness file.
        ///
        /// @param roleArg the role
        /// @param runningArg whether the process runs
        /// @param pidArg its pid
        /// @param startedAtNsArg when it started
        /// @param lastExitCodeArg its last exit code
        /// @param circuitBreakerOpenArg whether the agent stopped restarting it
        public ProcessStatusResult(final String roleArg, final boolean runningArg, final long pidArg,
                final long startedAtNsArg, final int lastExitCodeArg, final boolean circuitBreakerOpenArg) {
            this(roleArg, runningArg, pidArg, startedAtNsArg, lastExitCodeArg, circuitBreakerOpenArg, runningArg);
        }
    }

    /// Thrown by [AgentClient] implementations on network failure or
    /// non-2xx response. Carries the host id + role + reason text so the
    /// deploy driver can surface them in audit / status records.
    class AgentCallException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /// Creates an exception with the given detail message.
        ///
        /// @param message the detail message describing the failure
        public AgentCallException(final String message) {
            super(message);
        }

        /// Creates an exception with the given detail message and cause.
        ///
        /// @param message the detail message describing the failure
        /// @param cause the underlying cause of the failure
        public AgentCallException(final String message, final Throwable cause) {
            super(message, cause);
        }
    }
}
