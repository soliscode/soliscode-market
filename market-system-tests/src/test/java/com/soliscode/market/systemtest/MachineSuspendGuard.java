/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.platform.launcher.LauncherSession;
import org.junit.platform.launcher.LauncherSessionListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0224 — keeps the machine awake while a system-test fork runs, and says so loudly if it was
/// suspended anyway.
///
/// **Why.** Every venue context in a fork talks to an Aeron media driver and declares it dead
/// when the driver's keepalive is older than the client's driver timeout (10 s by default). If
/// the machine is suspended for longer than that, every Aeron client in every fork sees a stale
/// keepalive on wake, terminates, and unmaps its counters file. Artio's framer thread is still
/// running and reads one of those counters next: the JVM dies with `SIGSEGV` in
/// `FixSenderEndPoints.poll` / `Framer.doWork`, in several forks within milliseconds of each
/// other. On 2026-10-07 a macOS idle sleep of 402 s in the middle of a run did exactly that.
///
/// **What this does.** Registered as a JUnit Platform [LauncherSessionListener] (see
/// `META-INF/services`), so it runs once in each fork JVM:
///
/// - on macOS it starts `caffeinate -i -w <pid>`, which holds an idle-sleep assertion for as
///   long as the fork lives. It cannot prevent a forced sleep (closing the lid on battery);
/// - on every platform a daemon thread compares the wall clock with the monotonic clock once a
///   second. The monotonic clock stops while the machine is suspended, so a wall-clock advance
///   the monotonic clock did not see is a suspension. One longer than [#REPORT_THRESHOLD_MILLIS]
///   is logged at ERROR with its length, so a run that then fails with driver timeouts or a
///   crashed fork is recognisable as an invalid run and not a product defect;
/// - T-0381: a suspension of at least the halt limit (`market.test.suspend-halt-seconds`,
///   [#DEFAULT_HALT_SECONDS] by default: the driver timeout of the harness's Artio test clients,
///   which keep Aeron's 10 s default, so every shared test client in the fork has declared its
///   driver dead; the venues themselves allow 60 s) stops the fork. The guard writes
///   `target/machine-suspensions/suspension-<pid>-<time>.txt` under the module directory, logs
///   its path at ERROR and halts the JVM with [#HALT_STATUS]. On 2026-11-10 a 347 s lid-close
///   sleep left one fork crashed in Artio's framer and another, whose shared venue no longer
///   took logons, timing out every later class for 15 minutes. `scripts/release/system-suite.sh`
///   reads the files and reports the run as invalid. `0` turns the halt off.
public final class MachineSuspendGuard implements LauncherSessionListener {

    /// A suspension at least this long is reported. Half the default Aeron driver timeout.
    static final long REPORT_THRESHOLD_MILLIS = 5_000L;

    /// The halt limit when `market.test.suspend-halt-seconds` is not given: Aeron's default
    /// driver timeout, which the harness's Artio test clients keep (the venues' Aeron clients and
    /// embedded drivers allow 60 s).
    static final long DEFAULT_HALT_SECONDS = 10L;

    /// The exit status of a fork this stops.
    static final int HALT_STATUS = 88;

    private static final Logger LOG = LoggerFactory.getLogger(MachineSuspendGuard.class);
    private static final long SAMPLE_INTERVAL_MILLIS = 1_000L;

    private volatile @Nullable Process caffeinate;
    private volatile @Nullable Thread watchdog;

    /// Creates the guard. Called by the JUnit Platform through `ServiceLoader`.
    public MachineSuspendGuard() {
    }

    @Override
    public void launcherSessionOpened(final LauncherSession session) {
        if (isMac(System.getProperty("os.name", ""))) {
            caffeinate = startCaffeinate(ProcessHandle.current().pid());
        }
        long haltMillis = TimeUnit.SECONDS.toMillis(haltSeconds(System.getProperty(
                "market.test.suspend-halt-seconds")));
        Thread thread = new Thread(() -> watch(haltMillis), "machine-suspend-guard");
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
        Process process = caffeinate;
        if (process != null) {
            process.destroy();
        }
    }

    /// How long the machine was suspended between two samples: the wall-clock time that passed
    /// minus the monotonic time that passed, never negative. Scheduling delay moves both clocks
    /// together and so does not count; only time the monotonic clock did not see does.
    ///
    /// @param wallDeltaMillis      wall-clock milliseconds between the samples
    /// @param monotonicDeltaNanos  monotonic nanoseconds between the samples
    /// @return the suspended time in milliseconds
    static long suspendedMillis(final long wallDeltaMillis, final long monotonicDeltaNanos) {
        return Math.max(0L, wallDeltaMillis - TimeUnit.NANOSECONDS.toMillis(monotonicDeltaNanos));
    }

    /// The halt limit in seconds: the given property when it is a number of zero or more (zero:
    /// never halt), otherwise [#DEFAULT_HALT_SECONDS].
    ///
    /// @param property the value of `market.test.suspend-halt-seconds`, or `null`
    /// @return the limit
    static long haltSeconds(final @Nullable String property) {
        if (property == null || property.isBlank()) {
            return DEFAULT_HALT_SECONDS;
        }
        try {
            long value = Long.parseLong(property.trim());
            return value >= 0 ? value : DEFAULT_HALT_SECONDS;
        } catch (final NumberFormatException e) {
            return DEFAULT_HALT_SECONDS;
        }
    }

    /// Whether a suspension stops the fork.
    ///
    /// @param suspendedMillis the suspension's length
    /// @param haltMillis      the halt limit; `0` never halts
    /// @return `true` to halt
    static boolean halts(final long suspendedMillis, final long haltMillis) {
        return haltMillis > 0 && suspendedMillis >= haltMillis;
    }

    /// Whether the operating system is macOS.
    ///
    /// @param osName the `os.name` system property
    /// @return `true` for macOS
    static boolean isMac(final String osName) {
        return osName.toLowerCase(Locale.ROOT).contains("mac");
    }

    private void watch(final long haltMillis) {
        long wall = System.currentTimeMillis();
        long monotonic = System.nanoTime();
        while (!Thread.currentThread().isInterrupted()) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(SAMPLE_INTERVAL_MILLIS));
            long nowWall = System.currentTimeMillis();
            long nowMonotonic = System.nanoTime();
            long suspended = suspendedMillis(nowWall - wall, nowMonotonic - monotonic);
            if (suspended >= REPORT_THRESHOLD_MILLIS) {
                LOG.error("MACHINE SUSPENDED for about {} ms while system tests were running. Aeron clients "
                        + "time out their media driver after a pause this long, so driver-timeout errors, "
                        + "test timeouts or a crashed fork (SIGSEGV in Artio's framer) after this line come "
                        + "from the suspension, not from the code under test. Discard this run (T-0224).",
                        suspended);
            }
            if (halts(suspended, haltMillis)) {
                stop(suspended, nowWall);
            }
            wall = nowWall;
            monotonic = nowMonotonic;
        }
    }

    private static void stop(final long suspendedMillis, final long wokeAtMillis) {
        long pid = ProcessHandle.current().pid();
        Instant wokeAt = Instant.ofEpochMilli(wokeAtMillis);
        String text = "Fork " + pid + ": the machine was suspended for about " + suspendedMillis
                + " ms, until about " + wokeAt + ". The fork's Artio test clients have timed out their "
                + "Aeron media driver, so the run is invalid: discard it and run it again (T-0381).\n";
        Path file = Paths.get(System.getProperty("user.dir"), "target", "machine-suspensions",
                "suspension-" + pid + "-" + wokeAt.toString().replace(':', '-') + ".txt");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8);
            LOG.error("MACHINE SUSPENDED, STOPPING THE FORK: {}Recorded in {}.", text, file);
        } catch (final IOException | RuntimeException e) {
            LOG.error("MACHINE SUSPENDED, STOPPING THE FORK: {}The record could not be written ({}).",
                    text, e.toString());
        }
        Runtime.getRuntime().halt(HALT_STATUS);
    }

    private static @Nullable Process startCaffeinate(final long pid) {
        try {
            Process process = new ProcessBuilder("caffeinate", "-i", "-w", Long.toString(pid))
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            LOG.info("System-test fork {} holds a macOS idle-sleep assertion (caffeinate -i)", pid);
            return process;
        } catch (final IOException e) {
            LOG.warn("Could not start caffeinate; the machine may idle-sleep during the run: {}", e.toString());
            return null;
        }
    }
}
