/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.deploy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.market.orchestrator.agentclient.AgentClient;
import com.soliscode.market.orchestrator.host.HostStateReport;

/// Test substitute for [AgentClient] that records calls in memory and
/// returns scripted responses. Tests can flip
/// [#failNextStartProcess] to simulate agent failures.
final class FakeAgentClient implements AgentClient {

    boolean failNextStartProcess;
    /// T-0092: a started process is reported not running until this many status probes have seen it.
    int probesBeforeRunning;
    /// T-0092: a started process is reported with its circuit breaker open (it keeps exiting).
    boolean breakerOpens;
    /// T-0092: a running process is reported not ready until this many status probes have seen it run.
    int probesBeforeReady;
    /// A started process is unknown to the agent (no record) for this many status probes.
    int unknownProbes;
    int startCalls;
    int stopCalls;
    private int probes;
    private int readyProbes;

    private final AtomicLong nextPid = new AtomicLong(20000);
    private final Map<String, ProcessStatusResult> statusByKey = new HashMap<>();

    @Override
    public ProcessLaunchResult startProcess(final String hostId, final String role, final List<String> command) {
        startCalls++;
        if (failNextStartProcess) {
            failNextStartProcess = false;
            throw new AgentCallException("simulated startProcess failure");
        }
        long pid = nextPid.incrementAndGet();
        statusByKey.put(key(hostId, role), new ProcessStatusResult(
            role, true, pid, System.nanoTime(), -1, false));
        return new ProcessLaunchResult(role, pid, command);
    }

    @Override
    public boolean stopProcess(final String hostId, final String role) {
        stopCalls++;
        statusByKey.remove(key(hostId, role));
        return true;
    }

    @Override
    public Optional<ProcessStatusResult> processStatus(final String hostId, final String role) {
        ProcessStatusResult status = statusByKey.get(key(hostId, role));
        if (status != null && unknownProbes > 0) {
            unknownProbes--;
            return Optional.empty();
        }
        if (status != null && breakerOpens) {
            return Optional.of(new ProcessStatusResult(role, false, 0L, 0L, 1, true));
        }
        if (status != null && probes++ < probesBeforeRunning) {
            return Optional.of(new ProcessStatusResult(role, false, 0L, 0L, -1, false));
        }
        if (status != null && readyProbes++ < probesBeforeReady) {
            return Optional.of(new ProcessStatusResult(role, true, status.pid(), status.startedAtNs(), -1, false,
                false));
        }
        return Optional.ofNullable(status);
    }

    @Override
    public Optional<HostStateReport> hostReport(final String hostId) {
        return Optional.empty();
    }

    @Override
    public void resetBreaker(final String hostId, final String role) {
        // no-op
    }

    private static String key(final String hostId, final String role) {
        return hostId + ":" + role;
    }
}
