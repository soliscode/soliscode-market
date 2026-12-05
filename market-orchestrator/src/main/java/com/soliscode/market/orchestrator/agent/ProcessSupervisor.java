/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// Per-host process supervisor.
///
/// Owns the set of locally-supervised JVMs. Each role has at most one
/// running process at a time, tracked via [SupervisedProcess]. Lifecycle
/// rules per F-036 §requirements:
///
///   - **Start** (Rule AGT-1): `ProcessBuilder.start()` → record handle →
///     register `ProcessHandle.onExit()` to drive `onUnexpectedExit`.
///   - **Stop** (Rule AGT-3): `Process.destroy()` (SIGTERM equivalent on
///     POSIX); wait up to `gracefulShutdownTimeout`; if still alive,
///     `Process.destroyForcibly()` (SIGKILL) and emit `FORCED_KILL`.
///   - **Restart-on-crash** (Rule AGT-1): when `onExit` fires without a
///     prior explicit-stop, increment the circuit breaker; auto-restart
///     if the breaker is still closed; emit `CIRCUIT_OPEN` if the
///     breaker opens as a result.
///   - **Output** (T-0197): a child's stdout and stderr go to
///     `<logDir>/<role>.log` (appended) when a log directory is set, and
///     to the agent's own stdout otherwise. They are never left on an
///     unread pipe, which would block the child once the pipe filled.
///   - **Re-attach** (Rule AGT-7): on agent self-respawn, the caller
///     invokes [#reattach(String, long, List)] to attach to an
///     existing PID rather than start a new process.
///
/// Callers (the agent's REST API and the agent's main lifecycle) hold a
/// single `ProcessSupervisor`. All public methods are thread-safe.
public final class ProcessSupervisor {

    /// T-0522 (ADR 057 section 7): the exit status of a venue process that a shard fenced (a newer
    /// epoch of its producer). It is restarted and not counted towards the circuit breaker.
    public static final int FENCED_EXIT_STATUS = 71;

    /// The exit status recorded when it is not known (a process the agent re-attached to).
    public static final int UNKNOWN_EXIT_STATUS = -1;

    private static final Logger LOG = LoggerFactory.getLogger(ProcessSupervisor.class);

    private final Duration gracefulShutdownTimeout;
    private final CircuitBreakerFactory breakerFactory;
    private final ConcurrentHashMap<String, SupervisedProcess> processes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> stopRequested = new ConcurrentHashMap<>();
    private final BiConsumer<String, AgentEvent> auditSink;
    private final @Nullable Path logDir;

    /// Creates a supervisor whose children write to the agent's own stdout.
    ///
    /// @param gracefulShutdownTimeoutArg grace period granted on SIGTERM before SIGKILL
    /// @param breakerFactoryArg factory producing a circuit breaker per role
    /// @param auditSinkArg sink invoked with `(role, event)` for agent events
    public ProcessSupervisor(final Duration gracefulShutdownTimeoutArg,
                               final CircuitBreakerFactory breakerFactoryArg,
                               final BiConsumer<String, AgentEvent> auditSinkArg) {
        this(gracefulShutdownTimeoutArg, breakerFactoryArg, auditSinkArg, null);
    }

    /// Creates a supervisor with a shutdown grace period, breaker factory, audit sink and log directory.
    ///
    /// @param gracefulShutdownTimeoutArg grace period granted on SIGTERM before SIGKILL
    /// @param breakerFactoryArg factory producing a circuit breaker per role
    /// @param auditSinkArg sink invoked with `(role, event)` for agent events
    /// @param logDirArg directory for the per-role `<role>.log` files, or `null` for the agent's stdout
    public ProcessSupervisor(final Duration gracefulShutdownTimeoutArg,
                               final CircuitBreakerFactory breakerFactoryArg,
                               final BiConsumer<String, AgentEvent> auditSinkArg,
                               final @Nullable Path logDirArg) {
        this.gracefulShutdownTimeout = gracefulShutdownTimeoutArg;
        this.breakerFactory = breakerFactoryArg;
        this.auditSink = auditSinkArg;
        this.logDir = logDirArg;
    }

    /// Starts a process under the given role. If a process for the role
    /// is already running, throws `IllegalStateException`.
    ///
    /// @param role the role to start
    /// @param command the process command line, as argv tokens
    /// @return the newly started supervised process
    public SupervisedProcess start(final String role, final List<String> command) {
        return start(role, command, /*reattach*/ false, /*reattachPid*/ -1L);
    }

    /// Re-attaches to a process previously started under this role,
    /// known to be alive at the given PID (Rule AGT-7). If the PID is
    /// not alive on this host, the agent falls back to a fresh start.
    ///
    /// @param role the role to re-attach
    /// @param pid the PID believed to still be alive for the role
    /// @param command the process command line, as argv tokens
    /// @return the re-attached (or freshly started) supervised process
    public SupervisedProcess reattach(final String role, final long pid, final List<String> command) {
        return start(role, command, /*reattach*/ true, pid);
    }

    private SupervisedProcess start(final String role, final List<String> command,
                                      final boolean reattach, final long reattachPid) {
        if (processes.containsKey(role) && processes.get(role).isRunning()) {
            throw new IllegalStateException("Process already running for role " + role);
        }
        CircuitBreaker breaker = breakers.computeIfAbsent(role,
            r -> breakerFactory.create());
        if (breaker.isOpen()) {
            throw new IllegalStateException(
                "Circuit breaker open for role " + role
                + "; operator must `restart --force` to reset");
        }

        if (reattach) {
            Optional<ProcessHandle> existing = ProcessHandle.of(reattachPid);
            if (existing.isPresent() && existing.get().isAlive()) {
                long startedAtNs = System.nanoTime();
                SupervisedProcess sp = new SupervisedProcess(role, command)
                    .withHandle(existing.get(), startedAtNs);
                processes.put(role, sp);
                wireOnExit(role, existing.get());
                LOG.info("Reattached to existing process: role={} pid={}", role, reattachPid);
                auditSink.accept(role, AgentEvent.REATTACHED);
                return sp;
            }
            // Fall through to a fresh start.
            LOG.info("Reattach PID {} for role {} not alive; starting fresh", reattachPid, role);
        }

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process;
        try {
            // T-0092: a readiness file from an earlier run of the role is not this run's readiness.
            Optional<Path> readiness = new SupervisedProcess(role, command).readinessFile();
            if (readiness.isPresent()) {
                Files.deleteIfExists(readiness.get());
            }
            if (logDir != null) {
                Files.createDirectories(logDir);
                pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logDir.resolve(role + ".log").toFile()));
            } else {
                pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
            }
            process = pb.start();
        } catch (final IOException e) {
            auditSink.accept(role, AgentEvent.START_FAILED);
            throw new UncheckedIOException("Failed to start process for role " + role, e);
        }
        long startedAtNs = System.nanoTime();
        ProcessHandle handle = process.toHandle();
        SupervisedProcess sp = new SupervisedProcess(role, command).withHandle(handle, startedAtNs);
        processes.put(role, sp);
        stopRequested.put(role, false);
        wireOnExit(role, process);

        LOG.info("Started role={} pid={} cmd={}", role, handle.pid(), command);
        auditSink.accept(role, AgentEvent.STARTED);
        return sp;
    }

    // The callback handles its own outcome, so the stage whenComplete returns has nothing more to
    // report. (Not kept in a variable: ErrorProne asks for `_`, which Checkstyle refuses as a name.)
    @SuppressWarnings("FutureReturnValueIgnored")
    private void wireOnExit(final String role, final ProcessHandle handle) {
        handle.onExit().whenComplete((_, err) -> onProcessExit(role, UNKNOWN_EXIT_STATUS, err));
    }

    /// T-0522: a process the agent started is watched through its `Process`, which has its exit
    /// status (a `ProcessHandle` has none).
    // See the overload above for why the stage is not kept.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void wireOnExit(final String role, final Process process) {
        process.onExit().whenComplete((p, err) ->
                onProcessExit(role, p != null ? p.exitValue() : UNKNOWN_EXIT_STATUS, err));
    }

    private void onProcessExit(final String role, final int exitCode, final @Nullable Throwable err) {
        if (err != null) {
            LOG.warn("onExit completed with throwable for role={}: {}", role, err.getMessage());
        }

        SupervisedProcess prior = processes.get(role);
        long now = System.nanoTime();
        if (prior != null) {
            processes.put(role, prior.withStopped(exitCode, now));
        }
        boolean wasStopRequest = stopRequested.getOrDefault(role, false);
        if (wasStopRequest) {
            auditSink.accept(role, AgentEvent.STOPPED);
            stopRequested.put(role, false);
            return;
        }

        // T-0522 (ADR 057 section 7): a fenced process is restarted and not counted. Started again,
        // it reads its gateway's binding, and waits as a spare unless the binding names it.
        if (exitCode == FENCED_EXIT_STATUS) {
            LOG.info("Role {} exited fenced (status {}); restarting, not counted towards the circuit breaker",
                role, exitCode);
            auditSink.accept(role, AgentEvent.RESTARTING_AFTER_FENCE);
            restartAfterCrash(role, prior);
            return;
        }

        // Unexpected exit → consult breaker
        LOG.warn("Role {} exited unexpectedly (status {})", role, exitCode);
        if (recordCrash(role)) {
            LOG.warn("Circuit OPEN for role {} — auto-restart disabled until operator reset",
                role);
            auditSink.accept(role, AgentEvent.CIRCUIT_OPEN);
            return;
        }
        auditSink.accept(role, AgentEvent.RESTARTING_AFTER_CRASH);
        restartAfterCrash(role, prior);
    }

    /// Records an unexpected exit in the role's circuit breaker.
    ///
    /// @return whether the breaker opened
    private boolean recordCrash(final String role) {
        CircuitBreaker breaker = breakers.get(role);
        return breaker != null && breaker.recordFailure();
    }

    private void restartAfterCrash(final String role, final @Nullable SupervisedProcess prior) {
        if (prior != null) {
            try {
                start(role, prior.command());
            } catch (final RuntimeException restartFail) {
                LOG.warn("Auto-restart failed for role {}: {}", role, restartFail.getMessage());
                auditSink.accept(role, AgentEvent.START_FAILED);
            }
        }
    }

    /// Sends SIGTERM and waits up to `gracefulShutdownTimeout`; escalates
    /// to SIGKILL if needed. Returns true if the process exited within
    /// the graceful window, false if SIGKILL was needed.
    ///
    /// @param role the role to stop
    /// @return `true` if the process exited gracefully, `false` if SIGKILL was needed
    public boolean stop(final String role) {
        SupervisedProcess sp = processes.get(role);
        if (sp == null || !sp.isRunning()) {
            return true;
        }
        ProcessHandle handle = sp.handle().orElseThrow();
        stopRequested.put(role, true);
        handle.destroy();
        try {
            handle.onExit().get(gracefulShutdownTimeout.toMillis(), TimeUnit.MILLISECONDS);
            LOG.info("Stopped role={} pid={} (graceful)", role, handle.pid());
            return true;
        } catch (final java.util.concurrent.TimeoutException e) {
            LOG.warn("Role={} pid={} did not exit within {}; sending SIGKILL",
                role, handle.pid(), gracefulShutdownTimeout);
            handle.destroyForcibly();
            try {
                handle.onExit().get(2, TimeUnit.SECONDS);
            } catch (final Exception ignored) {
                // ignored — best effort
            }
            auditSink.accept(role, AgentEvent.FORCED_KILL);
            return false;
        } catch (final Exception e) {
            LOG.warn("Error stopping role={}: {}", role, e.getMessage());
            return false;
        }
    }

    /// Returns the supervised process for a role, if any.
    ///
    /// @param role the role to query
    /// @return the supervised process, or empty if none is supervised for the role
    public Optional<SupervisedProcess> get(final String role) {
        return Optional.ofNullable(processes.get(role));
    }

    /// Returns every currently-supervised process.
    ///
    /// @return every currently-supervised process
    public Collection<SupervisedProcess> all() {
        return processes.values();
    }

    /// Returns the circuit breaker for a role, if one exists.
    ///
    /// @param role the role to query
    /// @return the role's circuit breaker, or empty if none exists
    public Optional<CircuitBreaker> breaker(final String role) {
        return Optional.ofNullable(breakers.get(role));
    }

    /// Forces a breaker reset. Used by `restart --force` per Rule AGT-2.
    ///
    /// @param role the role whose circuit breaker to reset
    public void resetBreaker(final String role) {
        CircuitBreaker b = breakers.get(role);
        if (b != null) {
            b.reset();
            auditSink.accept(role, AgentEvent.CIRCUIT_RESET);
        }
    }

    /// Observable events the supervisor emits via the audit sink. The
    /// agent's audit writer maps these to `AuditRecord.EventType` values
    /// where appropriate (e.g. CIRCUIT_OPEN, FORCED_KILL).
    public enum AgentEvent {
        /// A process was started.
        STARTED,
        /// The agent re-attached to an already-running process.
        REATTACHED,
        /// A process was stopped.
        STOPPED,
        /// A process failed to start.
        START_FAILED,
        /// A process is being restarted after a crash.
        RESTARTING_AFTER_CRASH,
        /// T-0522: a process is being restarted after a fenced exit (status 71), not counted.
        RESTARTING_AFTER_FENCE,
        /// A role's circuit breaker opened.
        CIRCUIT_OPEN,
        /// A role's circuit breaker was reset.
        CIRCUIT_RESET,
        /// A process was forcibly killed via SIGKILL.
        FORCED_KILL
    }

    /// Factory used so tests can inject deterministic breakers (e.g.
    /// failureThreshold=2 for a short test) without changing the
    /// production agent's configuration.
    public interface CircuitBreakerFactory {
        /// Creates a fresh circuit breaker for a role.
        ///
        /// @return a new circuit breaker
        CircuitBreaker create();
    }
}
