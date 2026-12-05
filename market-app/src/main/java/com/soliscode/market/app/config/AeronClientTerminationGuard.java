/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;

import org.agrona.ErrorHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.aeron.Aeron;
import io.aeron.exceptions.AeronException;
import io.aeron.exceptions.ConductorServiceTimeoutException;
import io.aeron.exceptions.DriverTimeoutException;
import uk.co.real_logic.artio.CommonConfiguration;
import uk.co.real_logic.artio.ErrorHandlerFactory;

/// T-0225 — turns the death of an Aeron client into an orderly, logged process exit.
///
/// **The hazard.** An Aeron client declares its media driver dead when the driver's keepalive
/// is older than the client's driver timeout, or when its own conductor was not serviced for
/// too long. Either can follow a pause of the whole process (a suspended host, a frozen VM, a
/// very long safepoint). The client then terminates and, as its conductor closes, unmaps the
/// files its counters and log buffers live in. Threads that still use that client (Artio's
/// framer, a relay poll loop) read unmapped memory on their next cycle and the JVM dies with
/// `SIGSEGV`: no log line from the venue, no shutdown hooks, exit code 134.
///
/// **What the guard does.**
///
/// - It gives every Aeron client the venue creates a driver timeout taken from configuration
///   ([#driverTimeoutMs]; `market.artio.driver-timeout-seconds`, default 60 s) in place of
///   Aeron's 10 s default, so that ordinary stalls are ridden out.
/// - It wraps each client's error handler. A fatal Aeron error reaches that handler **on the
///   client's conductor thread, before the conductor closes and unmaps anything**. The guard
///   logs the cause, starts the normal shutdown (`System.exit` with [#EXIT_CODE], which runs
///   the application's shutdown hooks), and holds the conductor thread where it is. The
///   shutdown stops the threads that use the client first and only then closes the client,
///   which interrupts the held thread; the guard then lets it go and the unmap happens with
///   nobody left to read the memory.
/// - If the shutdown has not finished within the configured time
///   (`market.artio.termination-shutdown-timeout-seconds`, default 20 s) it halts the JVM with
///   the same exit code, so the process never lingers half-dead.
///
/// One instance per application context. [#shuttingDown] is called when the context starts to
/// close; Aeron errors during a normal shutdown are then left to the wrapped handler alone.
///
/// Thread safety: callable from any thread.
public final class AeronClientTerminationGuard {

    /// Exit status of a venue process stopped by this guard (`EX_SOFTWARE` from `sysexits.h`).
    public static final int EXIT_CODE = 70;
    /// T-0543 (ADR 056, section 1), T-0522 (ADR 057, section 7): exit status of a venue process that
    /// stopped because its producer is fenced in a matching shard (another process of the producer
    /// opened a newer epoch), and for nothing else. The orchestrator's supervisor restarts it without
    /// counting the exit towards its circuit breaker.
    public static final int FENCED_EXIT_CODE = 71;
    /// T-0522 (ADR 057, section 7): exit status of a venue process that stopped in an orderly way
    /// because it must start again and read its state back: a shard's log was restored under it, it
    /// lost the shard's output, or a takeover's read-back failed. Counted as a crash.
    public static final int READ_BACK_EXIT_CODE = 72;

    private static final Logger LOG = LoggerFactory.getLogger(AeronClientTerminationGuard.class);
    private static final long HOLD_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private final long driverTimeoutMs;
    private final long shutdownTimeoutMs;
    private final IntConsumer exit;
    private final IntConsumer halt;
    private final AtomicBoolean terminating = new AtomicBoolean();
    /// T-0543: the process is stopping because its producer is fenced; no Aeron client has died.
    private final AtomicBoolean fencedStop = new AtomicBoolean();
    private volatile boolean shuttingDown;
    private volatile boolean halted;

    /// Creates a guard that exits and halts the real JVM.
    ///
    /// @param driverTimeoutMsArg   driver timeout applied to the Aeron clients, in milliseconds
    /// @param shutdownTimeoutMsArg how long the orderly shutdown may take before the JVM is halted
    public AeronClientTerminationGuard(final long driverTimeoutMsArg, final long shutdownTimeoutMsArg) {
        this(driverTimeoutMsArg, shutdownTimeoutMsArg, System::exit, code -> Runtime.getRuntime().halt(code));
    }

    /// Creates a guard with the exit and halt actions supplied (tests).
    ///
    /// @param driverTimeoutMsArg   driver timeout applied to the Aeron clients, in milliseconds
    /// @param shutdownTimeoutMsArg how long the orderly shutdown may take before `haltArg` runs
    /// @param exitArg              starts the orderly shutdown; receives [#EXIT_CODE]
    /// @param haltArg              stops the process at once; receives [#EXIT_CODE]
    AeronClientTerminationGuard(final long driverTimeoutMsArg, final long shutdownTimeoutMsArg,
                                final IntConsumer exitArg, final IntConsumer haltArg) {
        if (driverTimeoutMsArg <= 0 || shutdownTimeoutMsArg <= 0) {
            throw new IllegalArgumentException("timeouts must be positive: driver=" + driverTimeoutMsArg
                    + "ms shutdown=" + shutdownTimeoutMsArg + "ms");
        }
        this.driverTimeoutMs = driverTimeoutMsArg;
        this.shutdownTimeoutMs = shutdownTimeoutMsArg;
        this.exit = Objects.requireNonNull(exitArg, "exit");
        this.halt = Objects.requireNonNull(haltArg, "halt");
    }

    /// The driver timeout the guard applies, in milliseconds.
    ///
    /// @return the driver timeout
    public long driverTimeoutMs() {
        return driverTimeoutMs;
    }

    /// Whether an Aeron client has terminated and the process is being stopped.
    ///
    /// @return `true` once a fatal Aeron error was seen outside a normal shutdown
    public boolean isTerminating() {
        return terminating.get();
    }

    /// Tells the guard the application context is closing: from here on a dying Aeron client is
    /// part of the shutdown and needs no reaction.
    public void shuttingDown() {
        shuttingDown = true;
    }

    /// Protects the Aeron client of an Artio engine or library: sets the driver timeout and
    /// wraps Artio's error handler, through which Artio routes its Aeron client's errors.
    ///
    /// @param configuration the engine or library configuration, before it is launched
    /// @param clientName    a name for the log, e.g. `oe-engine`
    public void protect(final CommonConfiguration configuration, final String clientName) {
        configuration.aeronContext().driverTimeoutMs(driverTimeoutMs);
        final ErrorHandlerFactory previous = configuration.errorHandlerFactory();
        configuration.errorHandlerFactory(errorBuffer -> wrap(clientName, previous.make(errorBuffer)));
    }

    /// Protects an Aeron client the venue creates itself: sets the driver timeout and the
    /// error handler.
    ///
    /// @param context                 the client's context, before `Aeron.connect`
    /// @param clientName              a name for the log, e.g. `md-relay`
    /// @param configuredDriverTimeout a driver timeout configured for this client in
    ///                                milliseconds, or `0` to use the guard's
    /// @return `context`
    public Aeron.Context protect(final Aeron.Context context, final String clientName,
                                 final long configuredDriverTimeout) {
        context.driverTimeoutMs(configuredDriverTimeout > 0 ? configuredDriverTimeout : driverTimeoutMs);
        context.errorHandler(wrap(clientName,
                error -> LOG.error("Aeron client '{}' reported an error", clientName, error)));
        return context;
    }

    /// Wraps an error handler: every error goes to `delegate` first, and a fatal one then stops
    /// the process as described on the class. The returned handler may hold its calling thread.
    ///
    /// @param clientName a name for the log
    /// @param delegate   the handler that records the error
    /// @return the guarding handler
    public ErrorHandler wrap(final String clientName, final ErrorHandler delegate) {
        Objects.requireNonNull(clientName, "clientName");
        Objects.requireNonNull(delegate, "delegate");
        return error -> {
            delegate.onError(error);
            if (isFatal(error) && begin(clientName, error)) {
                holdUntilReleased();
            }
        };
    }

    /// Reports an exception that escaped a poll of an Artio library. A library's Aeron client
    /// is driven by the polling thread itself and rethrows its errors to the caller, so there
    /// is no conductor to hold: the thread should simply stop polling.
    ///
    /// @param clientName a name for the log
    /// @param error      what the poll threw
    /// @return `true` if the error was fatal and the process is being stopped (or the context
    ///         is already closing); the caller should stop polling
    public boolean onPollFailure(final String clientName, final Throwable error) {
        if (!isFatal(error)) {
            return false;
        }
        begin(clientName, error);
        return true;
    }

    /// Closes an Artio engine or library at context shutdown, unless the process is stopping
    /// because an Aeron client terminated. In that case the graceful close cannot work: it
    /// needs the dead client to log the libraries out, and retries without end. The component
    /// is left as it is; its conductor stays held by the guard and the process exits.
    ///
    /// @param name      the component's bean name, for the log
    /// @param component the engine or library
    public void closeUnlessTerminating(final String name, final AutoCloseable component) {
        if (terminating.get()) {
            LOG.warn("Not closing '{}' gracefully: an Aeron client has terminated and the process is exiting", name);
            return;
        }
        try {
            component.close();
        } catch (final Exception e) {
            LOG.warn("Closing '{}' failed", name, e);
        }
    }

    /// Whether an error means the Aeron client is finished: the driver timed out, the conductor
    /// was not serviced in time, or Aeron classed the error as fatal.
    ///
    /// @param error the error an Aeron client reported
    /// @return `true` if the client cannot continue
    public static boolean isFatal(final Throwable error) {
        return error instanceof DriverTimeoutException
                || error instanceof ConductorServiceTimeoutException
                || (error instanceof AeronException aeron && aeron.category() == AeronException.Category.FATAL);
    }

    /// T-0543 (ADR 056, section 1): stops the process, once and in an orderly way, because its
    /// producer is fenced: another process of the producer holds the epoch now, or a shard's log was
    /// restored under this one. The shutdown closes the acceptor and disconnects the sessions; the
    /// producer sends the shards nothing more. If the shutdown does not finish in the configured
    /// time, the JVM is halted with the same status. Does nothing if the context is already closing.
    ///
    /// @param cause what fenced the producer, for the log
    public void stopFenced(final String cause) {
        stopOrderly("fenced", cause, FENCED_EXIT_CODE);
    }

    /// T-0522 (ADR 057, section 7): stops the process as [#stopFenced] does, with
    /// [#READ_BACK_EXIT_CODE]: it must start again and read its state back (a shard's log restored
    /// under it, the shard's output lost, a takeover's read-back failed).
    ///
    /// @param cause why, for the log
    public void stopToReadBack(final String cause) {
        stopOrderly("unable to go on", cause, READ_BACK_EXIT_CODE);
    }

    private void stopOrderly(final String what, final String cause, final int status) {
        // Its own flag: the Aeron clients are alive, so the shutdown closes the FIX engine and its
        // library in the ordinary way, which logs the sessions out ([#closeUnlessTerminating]).
        if (shuttingDown || terminating.get() || !fencedStop.compareAndSet(false, true)) {
            return;
        }
        LOG.error("This process is {} ({}). It serves nothing more: it is stopping now, in an orderly way, "
                + "with exit code {}.", what, cause, status);
        start("cluster-fence-exit", () -> exit.accept(status));
        start("cluster-fence-watchdog", () -> haltAfterTimeout(status));
    }

    /// Starts stopping the process, once. Returns `false` when the context is already closing.
    private boolean begin(final String clientName, final Throwable error) {
        if (shuttingDown) {
            return false;
        }
        if (terminating.compareAndSet(false, true)) {
            LOG.error("Aeron client '{}' has terminated ({}). Its memory-mapped buffers are about to be "
                    + "released, so the process is stopping now, in an orderly way, with exit code {}. "
                    + "Usual causes: the process or its host was paused for longer than the Aeron driver "
                    + "timeout ({} ms), or the media driver died.",
                    clientName, error.toString(), EXIT_CODE, driverTimeoutMs, error);
            start("aeron-termination-exit", () -> exit.accept(EXIT_CODE));
            start("aeron-termination-watchdog", () -> haltAfterTimeout(EXIT_CODE));
        }
        return true;
    }

    /// Keeps the calling (conductor) thread from closing its client until the shutdown closes
    /// that client deliberately, which interrupts this thread, or until the watchdog has halted.
    private void holdUntilReleased() {
        while (!halted) {
            if (Thread.interrupted()) {
                // Restore the flag for the conductor's own shutdown handling.
                Thread.currentThread().interrupt();
                return;
            }
            LockSupport.parkNanos(HOLD_PARK_NANOS);
        }
    }

    private void haltAfterTimeout(final int status) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(shutdownTimeoutMs);
        while (System.nanoTime() < deadline) {
            LockSupport.parkNanos(HOLD_PARK_NANOS);
        }
        LOG.error("Orderly shutdown did not finish within {} ms; halting with status {}", shutdownTimeoutMs, status);
        halted = true;
        halt.accept(status);
    }

    private static void start(final String name, final Runnable task) {
        final Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }
}
