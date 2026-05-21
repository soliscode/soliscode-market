package com.soliscode.market.orchestrator.agent;

import java.util.List;
import java.util.Optional;

/// One process under [ProcessSupervisor]'s management.
///
/// Wraps the JVM-level [ProcessHandle] with the orchestrator's
/// supervisory metadata: role, command line, restart history. The
/// supervisor holds these in a `ConcurrentHashMap` keyed on role.
///
/// Lifecycle: a `SupervisedProcess` is created when the agent receives
/// a start command, retained while the JVM runs, and is mutated (via
/// [#withHandle(ProcessHandle, long)] and [#withStopped(int, long)])
/// across restarts. The handle is `Optional.empty()` between an observed
/// exit and the next start (e.g. while the circuit breaker considers
/// whether to auto-restart).
public final class SupervisedProcess {

    private final String role;
    private final List<String> command;
    private final Optional<ProcessHandle> handle;
    private final long startedAtNs;
    private final Optional<Integer> lastExitCode;
    private final long lastExitAtNs;

    public SupervisedProcess(final String roleArg, final List<String> commandArg) {
        this(roleArg, List.copyOf(commandArg), Optional.empty(), 0L, Optional.empty(), 0L);
    }

    private SupervisedProcess(final String roleArg, final List<String> commandArg,
                                final Optional<ProcessHandle> handleArg,
                                final long startedAtNsArg,
                                final Optional<Integer> lastExitCodeArg,
                                final long lastExitAtNsArg) {
        if (roleArg == null || roleArg.isBlank()) {
            throw new IllegalArgumentException("role required");
        }
        if (commandArg == null || commandArg.isEmpty()) {
            throw new IllegalArgumentException("command must be non-empty");
        }
        this.role = roleArg;
        this.command = commandArg;
        this.handle = handleArg;
        this.startedAtNs = startedAtNsArg;
        this.lastExitCode = lastExitCodeArg;
        this.lastExitAtNs = lastExitAtNsArg;
    }

    public String role() { return role; }
    public List<String> command() { return command; }
    public Optional<ProcessHandle> handle() { return handle; }
    public long startedAtNs() { return startedAtNs; }
    public Optional<Integer> lastExitCode() { return lastExitCode; }
    public long lastExitAtNs() { return lastExitAtNs; }

    public boolean isRunning() {
        return handle.map(ProcessHandle::isAlive).orElse(false);
    }

    public long pid() {
        return handle.map(ProcessHandle::pid).orElse(-1L);
    }

    public SupervisedProcess withHandle(final ProcessHandle h, final long startedAtNsArg) {
        return new SupervisedProcess(role, command, Optional.of(h), startedAtNsArg,
            Optional.empty(), 0L);
    }

    public SupervisedProcess withStopped(final int exitCode, final long stoppedAtNs) {
        return new SupervisedProcess(role, command, Optional.empty(), startedAtNs,
            Optional.of(exitCode), stoppedAtNs);
    }
}
