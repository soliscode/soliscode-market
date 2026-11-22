/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.nio.file.Files;
import java.nio.file.Path;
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

    /// The command-line option by which a process declares a readiness file (T-0092): the process
    /// creates the file once it is ready for traffic, which may be later than its start (a matching
    /// cluster member, once it has joined the cluster and caught up).
    public static final String READINESS_FILE_OPTION = "--market.readiness-file=";

    private final String role;
    private final List<String> command;
    private final Optional<ProcessHandle> handle;
    private final long startedAtNs;
    private final Optional<Integer> lastExitCode;
    private final long lastExitAtNs;

    /// Creates a not-yet-started supervised process for a role.
    ///
    /// @param roleArg the role this process serves
    /// @param commandArg the process command line, as argv tokens (non-empty)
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

    /// Returns the role this process serves.
    ///
    /// @return the role
    public String role() { return role; }

    /// Returns the process command line.
    ///
    /// @return the argv tokens of the command line
    public List<String> command() { return command; }

    /// Returns the JVM process handle, if the process is currently attached.
    ///
    /// @return the process handle, or empty if not attached
    public Optional<ProcessHandle> handle() { return handle; }

    /// Returns the start time in nanoseconds, or 0 if never started.
    ///
    /// @return the start time in nanoseconds
    public long startedAtNs() { return startedAtNs; }

    /// Returns the most recent exit code, if the process has exited.
    ///
    /// @return the last exit code, or empty if it has not exited
    public Optional<Integer> lastExitCode() { return lastExitCode; }

    /// Returns the most recent exit time in nanoseconds, or 0 if never exited.
    ///
    /// @return the last exit time in nanoseconds
    public long lastExitAtNs() { return lastExitAtNs; }

    /// Returns whether the process is currently running.
    ///
    /// @return `true` if the process is attached and alive
    public boolean isRunning() {
        return handle.map(ProcessHandle::isAlive).orElse(false);
    }

    /// The readiness file the command declares, if any.
    ///
    /// @return the file, or empty
    public Optional<Path> readinessFile() {
        return command.stream().filter(token -> token.startsWith(READINESS_FILE_OPTION))
            .map(token -> Path.of(token.substring(READINESS_FILE_OPTION.length()))).findFirst();
    }

    /// Whether the process is ready for traffic: running, and, if it declares a readiness file,
    /// that file exists.
    ///
    /// @return `true` once ready
    public boolean isReady() {
        return isRunning() && readinessFile().map(Files::exists).orElse(true);
    }

    /// Returns the process id, or -1 if not attached.
    ///
    /// @return the PID, or -1 if no process is attached
    public long pid() {
        return handle.map(ProcessHandle::pid).orElse(-1L);
    }

    /// Returns a copy attached to the given handle and start time.
    ///
    /// @param h the JVM process handle to attach
    /// @param startedAtNsArg the start time in nanoseconds
    /// @return a copy attached to the handle, with cleared exit state
    public SupervisedProcess withHandle(final ProcessHandle h, final long startedAtNsArg) {
        return new SupervisedProcess(role, command, Optional.of(h), startedAtNsArg,
            Optional.empty(), 0L);
    }

    /// Returns a copy marked stopped with the given exit code and time.
    ///
    /// @param exitCode the observed exit code
    /// @param stoppedAtNs the exit time in nanoseconds
    /// @return a detached copy carrying the exit code and time
    public SupervisedProcess withStopped(final int exitCode, final long stoppedAtNs) {
        return new SupervisedProcess(role, command, Optional.empty(), startedAtNs,
            Optional.of(exitCode), stoppedAtNs);
    }
}
