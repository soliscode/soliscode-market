/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0295 — stops a system-test fork that has stopped making progress, after writing down why.
///
/// **Why.** A fork can hang for good: on 2026-10-27 a Topology C venue's Artio engine wedged
/// (its indexer waited forever for an archive recording, so its framer blocked), and closing the
/// bundle before the next class waited on that framer. Nothing bounded the wait, and the suite
/// sat idle for 80 minutes until it was stopped by hand.
///
/// **What this does.** Registered as a JUnit Platform [LauncherSessionListener] (see
/// `META-INF/services`), so it runs once in each fork JVM. It notes the time of every test
/// started or finished. When no test has started or finished for the stall limit
/// (`market.test.stall-limit-seconds`, [#DEFAULT_STALL_LIMIT_SECONDS] by default: several times
/// the longest test and the longest class boot), it
///
/// 1. writes every thread's full stack, with the locks each holds and waits on, to
///    `target/fork-stalls/fork-stall-<pid>-<time>.txt` under the module directory (outside the
///    fork's temporary folder, so it outlives the run);
/// 2. logs the file's path at ERROR;
/// 3. halts the JVM. Surefire then reports the fork as crashed, and the run fails within minutes
///    instead of hanging.
public final class ForkStallWatchdog implements LauncherSessionListener {

    /// The stall limit when `market.test.stall-limit-seconds` is not given. The longest test takes
    /// about 2.5 minutes; a class's contexts boot in under a minute.
    static final long DEFAULT_STALL_LIMIT_SECONDS = 600L;

    /// The exit status of a fork this stops.
    static final int HALT_STATUS = 87;

    private static final Logger LOG = LoggerFactory.getLogger(ForkStallWatchdog.class);
    private static final long SAMPLE_INTERVAL_MILLIS = 5_000L;

    private volatile long lastProgressNanos = System.nanoTime();
    private volatile String lastProgress = "fork started";
    private volatile @Nullable Thread watchdog;

    /// Creates the watchdog. Called by the JUnit Platform through `ServiceLoader`.
    public ForkStallWatchdog() {
    }

    @Override
    public void launcherSessionOpened(final LauncherSession session) {
        long limitNanos = TimeUnit.SECONDS.toNanos(stallLimitSeconds(System.getProperty(
                "market.test.stall-limit-seconds")));
        session.getLauncher().registerTestExecutionListeners(new TestExecutionListener() {
            @Override
            public void executionStarted(final TestIdentifier id) {
                progress("started " + id.getLegacyReportingName() + " (" + id.getDisplayName() + ")");
            }

            @Override
            public void executionFinished(final TestIdentifier id, final TestExecutionResult result) {
                progress("finished " + id.getLegacyReportingName() + " (" + result.getStatus() + ")");
            }
        });
        Thread thread = new Thread(() -> watch(limitNanos), "fork-stall-watchdog");
        thread.setDaemon(true);
        watchdog = thread;
        thread.start();
    }

    @Override
    public void launcherSessionClosed(final LauncherSession session) {
        Thread thread = watchdog;
        if (thread != null) {
            thread.interrupt();
        }
    }

    /// The stall limit in seconds: the given property when it is a positive number, otherwise
    /// [#DEFAULT_STALL_LIMIT_SECONDS].
    ///
    /// @param property the value of `market.test.stall-limit-seconds`, or `null`
    /// @return the limit
    static long stallLimitSeconds(final @Nullable String property) {
        if (property == null || property.isBlank()) {
            return DEFAULT_STALL_LIMIT_SECONDS;
        }
        try {
            long value = Long.parseLong(property.trim());
            return value > 0 ? value : DEFAULT_STALL_LIMIT_SECONDS;
        } catch (final NumberFormatException e) {
            return DEFAULT_STALL_LIMIT_SECONDS;
        }
    }

    /// Whether the fork has stalled: no progress for at least the limit.
    ///
    /// @param nowNanos          the monotonic time now
    /// @param lastProgressNanos the monotonic time of the last test started or finished
    /// @param limitNanos        the stall limit
    /// @return `true` if stalled
    static boolean stalled(final long nowNanos, final long lastProgressNanos, final long limitNanos) {
        return nowNanos - lastProgressNanos >= limitNanos;
    }

    /// Every live thread's full stack, with the locks it holds and the one it waits on.
    ///
    /// @return the dump
    static String threadDump() {
        StringBuilder out = new StringBuilder(64 * 1024);
        for (final ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            out.append('"').append(info.getThreadName()).append("\" #").append(info.getThreadId())
                    .append(info.isDaemon() ? " daemon" : "").append(' ').append(info.getThreadState());
            LockInfo waitingOn = info.getLockInfo();
            if (waitingOn != null) {
                out.append(" on ").append(waitingOn);
                if (info.getLockOwnerName() != null) {
                    out.append(" owned by \"").append(info.getLockOwnerName()).append('"');
                }
            }
            out.append('\n');
            StackTraceElement[] stack = info.getStackTrace();
            for (int i = 0; i < stack.length; i++) {
                out.append("\tat ").append(stack[i]).append('\n');
                for (final MonitorInfo monitor : info.getLockedMonitors()) {
                    if (monitor.getLockedStackDepth() == i) {
                        out.append("\t- locked ").append(monitor).append('\n');
                    }
                }
            }
            for (final LockInfo sync : info.getLockedSynchronizers()) {
                out.append("\t- holds ").append(sync).append('\n');
            }
            out.append('\n');
        }
        return out.toString();
    }

    private void progress(final String what) {
        lastProgress = what;
        lastProgressNanos = System.nanoTime();
    }

    private void watch(final long limitNanos) {
        while (!Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(SAMPLE_INTERVAL_MILLIS));
            if (stalled(System.nanoTime(), lastProgressNanos, limitNanos)) {
                stop(limitNanos);
            }
        }
    }

    private void stop(final long limitNanos) {
        long pid = ProcessHandle.current().pid();
        String header = "Fork " + pid + " made no test progress for " + TimeUnit.NANOSECONDS.toSeconds(limitNanos)
                + " s; the last was: " + lastProgress + "\n\n";
        Path file = Paths.get(System.getProperty("user.dir"), "target", "fork-stalls",
                "fork-stall-" + pid + "-" + Instant.now().toString().replace(':', '-') + ".txt");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, header + threadDump(), StandardCharsets.UTF_8);
            LOG.error("FORK STALLED: {}Thread dump in {}. Stopping the fork (T-0295).", header, file);
        } catch (final IOException | RuntimeException e) {
            LOG.error("FORK STALLED: {}The thread dump could not be written ({}). Stopping the fork (T-0295).",
                    header, e.toString());
        }
        Runtime.getRuntime().halt(HALT_STATUS);
    }
}
