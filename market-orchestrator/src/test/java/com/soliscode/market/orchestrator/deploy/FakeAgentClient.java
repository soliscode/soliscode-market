package com.soliscode.market.orchestrator.deploy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.soliscode.market.orchestrator.coordinator.AgentClient;
import com.soliscode.market.orchestrator.host.HostStateReport;

/// Test substitute for [AgentClient] that records calls in memory and
/// returns scripted responses. Tests can flip
/// [#failNextStartProcess] to simulate agent failures.
final class FakeAgentClient implements AgentClient {

    boolean failNextStartProcess;
    int startCalls;
    int stopCalls;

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
        return Optional.ofNullable(statusByKey.get(key(hostId, role)));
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
