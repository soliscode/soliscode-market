package com.soliscode.market.systemtest;

import java.io.IOException;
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
///   crashed fork is recognisable as an invalid run and not a product defect.
public final class MachineSuspendGuard implements LauncherSessionListener {

    /// A suspension at least this long is reported. Half the default Aeron driver timeout.
    static final long REPORT_THRESHOLD_MILLIS = 5_000L;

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
        Thread thread = new Thread(this::watch, "machine-suspend-guard");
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

    /// Whether the operating system is macOS.
    ///
    /// @param osName the `os.name` system property
    /// @return `true` for macOS
    static boolean isMac(final String osName) {
        return osName.toLowerCase(Locale.ROOT).contains("mac");
    }

    private void watch() {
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
            wall = nowWall;
            monotonic = nowMonotonic;
        }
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
