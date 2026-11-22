/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

/// T-0257: tells a caller that started the venue (an orchestrator, a test harness, the simulator)
/// that it can take logons, without the web server.
///
/// Once the application has started, every Artio library has connected to its engine and the
/// order-entry acceptor has finished recovery, it logs `VENUE_READY` and, where
/// `market.readiness-file` is set, writes that file (atomically). The file says
/// `ready=true` with the process id and the ports bound (T-0270: those the venue chose, for a
/// port given as `0`). It is deleted
/// when the venue begins to stop, and at start-up if a previous run left it behind, so its
/// presence always means a venue that takes logons.
///
/// Thread safety: [#markReady] runs once, on the thread that publishes the application-ready
/// event; [#markStopping] on the one that closes the context.
public final class VenueReadiness {

    private static final Logger LOG = LoggerFactory.getLogger(VenueReadiness.class);
    private static final Duration POLL = Duration.ofMillis(20);

    private final @Nullable Path file;
    private final Collection<BooleanSupplier> conditions;
    private final Duration timeout;
    private final Supplier<String> description;
    private volatile boolean ready;

    /// Creates the readiness signal and removes a file a previous run left behind.
    ///
    /// @param fileArg where to write the readiness file, or `null` for the log line only
    /// @param conditionsArg what must hold before the venue is ready (libraries connected,
    ///        recovery complete)
    /// @param timeoutArg how long to wait for them before reporting that the venue is not ready
    /// @param descriptionArg the ports, written into the file and the log line
    public VenueReadiness(final @Nullable Path fileArg, final Collection<BooleanSupplier> conditionsArg,
            final Duration timeoutArg, final String descriptionArg) {
        this(fileArg, conditionsArg, timeoutArg, () -> descriptionArg);
    }

    /// Creates the readiness signal and removes a file a previous run left behind.
    ///
    /// @param fileArg where to write the readiness file, or `null` for the log line only
    /// @param conditionsArg what must hold before the venue is ready (libraries connected,
    ///        recovery complete)
    /// @param timeoutArg how long to wait for them before reporting that the venue is not ready
    /// @param descriptionArg the ports, as `key=value` pairs separated by `", "`; T-0270: asked
    ///        for once the conditions hold, when the acceptors have bound
    public VenueReadiness(final @Nullable Path fileArg, final Collection<BooleanSupplier> conditionsArg,
            final Duration timeoutArg, final Supplier<String> descriptionArg) {
        this.file = fileArg;
        this.conditions = conditionsArg;
        this.timeout = timeoutArg;
        this.description = descriptionArg;
        delete("left by a previous run");
    }

    /// Waits for the conditions, then logs `VENUE_READY` and writes the file.
    ///
    /// @return `true` if the venue became ready within the timeout
    public boolean markReady() {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!allHold()) {
            if (System.nanoTime() - deadline >= 0) {
                LOG.error("VENUE_NOT_READY: the venue's libraries or recovery did not complete within {}; "
                        + "no readiness file written", timeout);
                return false;
            }
            LockSupport.parkNanos(POLL.toNanos());
        }
        String ports = description.get();
        Path target = file;
        if (target != null) {
            write(target, ports);
        }
        ready = true;
        LOG.info("VENUE_READY: {}{}", ports, target != null ? " (readiness file " + target + ")" : "");
        return true;
    }

    /// Withdraws the signal: the venue is stopping.
    public void markStopping() {
        ready = false;
        delete("the venue is stopping");
    }

    /// Whether the venue has reported itself ready and not begun to stop.
    ///
    /// @return `true` while ready
    public boolean isReady() {
        return ready;
    }

    private boolean allHold() {
        for (final BooleanSupplier condition : conditions) {
            if (!condition.getAsBoolean()) {
                return false;
            }
        }
        return true;
    }

    private void write(final Path target, final String ports) {
        String content = "ready=true\npid=" + ProcessHandle.current().pid() + "\n" + ports.replace(", ", "\n")
                + "\nsince=" + Instant.ofEpochMilli(RealTime.millis()) + "\n";
        try {
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = target.resolveSibling(target.getFileName() + ".tmp");
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to write the readiness file " + target, e);
        }
    }

    private void delete(final String why) {
        Path target = file;
        if (target == null) {
            return;
        }
        try {
            if (Files.deleteIfExists(target)) {
                LOG.info("Readiness file {} removed: {}", target, why);
            }
        } catch (final IOException e) {
            LOG.warn("Failed to remove the readiness file {}: {}", target, e.getMessage());
        }
    }
}
