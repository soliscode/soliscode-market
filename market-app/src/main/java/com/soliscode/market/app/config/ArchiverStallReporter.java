/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.app.config;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// T-0295 — the idle strategy of an Artio engine's archiver, which says so when the engine has
/// been waiting too long.
///
/// **Why.** An Artio engine that logs messages finds the archive recording of each publication it
/// indexes or sends from by spinning on this idle strategy (`RecordingIdLookup.getRecordingId`)
/// until the recording's position counter appears, with no limit. If the publication is never
/// recorded, the engine's indexer waits for good; its replayer, on the same thread, stops draining
/// the framer's commands; the framer then blocks, so no session logs on and no library connects;
/// and closing the engine, which waits for the framer on this same idle strategy, never returns.
/// On 2026-10-27 a Topology C test venue did exactly that and said nothing.
///
/// **What this does.** Artio's agent loops call [#idle(int)]; its waits (for a recording, for the
/// framer to close) call [#idle()] until the awaited state comes, then [#reset()]. A thread that
/// has called [#idle()] for [#REPORT_AFTER_NANOS] without a reset is reported once at ERROR, with
/// its stack and the media driver's publication, subscription and archive-recording counters: a
/// publication or image with no recording counter for its session is what the engine waits for.
/// The wait itself is not changed. Each thread idles on its own [BackoffIdleStrategy], where
/// Artio shares one instance between its archiver, framer and closing threads.
///
/// Thread safety: thread-safe; each calling thread has its own state.
final class ArchiverStallReporter implements IdleStrategy {

    /// How long one thread may wait before it is reported: 2 s. A recording appears within
    /// milliseconds. The report comes this soon so that the counters it lists still show a
    /// publication that has just closed (Aeron keeps one for about 5 s).
    static final long REPORT_AFTER_NANOS = TimeUnit.SECONDS.toNanos(2);

    private static final Logger LOG = LoggerFactory.getLogger(ArchiverStallReporter.class);

    private final String engineName;
    private final Supplier<String> aeronDirectory;
    private final LongSupplier nanoClock;
    private final ThreadLocal<Wait> waits = ThreadLocal.withInitial(Wait::new);

    /// One thread's wait: its own backoff, when it began waiting (0 when not waiting), and
    /// whether it has been reported.
    private static final class Wait {
        private final BackoffIdleStrategy backoff = new BackoffIdleStrategy();
        private long sinceNanos;
        private boolean reported;
    }

    /// Creates the reporter for one engine.
    ///
    /// @param engineNameArg     the engine, for the log
    /// @param aeronDirectoryArg the engine's media-driver directory, read when a wait is reported
    ArchiverStallReporter(final String engineNameArg, final Supplier<String> aeronDirectoryArg) {
        this(engineNameArg, aeronDirectoryArg, System::nanoTime);
    }

    /// Creates the reporter on the given clock (tests).
    ///
    /// @param engineNameArg     the engine, for the log
    /// @param aeronDirectoryArg the engine's media-driver directory, read when a wait is reported
    /// @param nanoClockArg      a monotonic clock in nanoseconds
    ArchiverStallReporter(final String engineNameArg, final Supplier<String> aeronDirectoryArg,
            final LongSupplier nanoClockArg) {
        this.engineName = engineNameArg;
        this.aeronDirectory = aeronDirectoryArg;
        this.nanoClock = nanoClockArg;
    }

    @Override
    public void idle(final int workCount) {
        Wait wait = waits.get();
        if (workCount > 0) {
            wait.sinceNanos = 0L;
            wait.reported = false;
        }
        wait.backoff.idle(workCount);
    }

    @Override
    public void idle() {
        Wait wait = waits.get();
        if (waitedTooLong(wait)) {
            wait.reported = true;
            report(TimeUnit.NANOSECONDS.toMillis(nanoClock.getAsLong() - wait.sinceNanos));
        }
        wait.backoff.idle();
    }

    @Override
    public void reset() {
        Wait wait = waits.get();
        wait.sinceNanos = 0L;
        wait.reported = false;
        wait.backoff.reset();
    }

    @Override
    public String alias() {
        return "archiver-stall-reporter";
    }

    /// Whether the calling thread is reported now: it has waited [#REPORT_AFTER_NANOS] and has
    /// not been reported in this wait. Starts the wait's clock on its first call.
    private boolean waitedTooLong(final Wait wait) {
        long now = nanoClock.getAsLong();
        if (wait.sinceNanos == 0L) {
            wait.sinceNanos = now == 0L ? 1L : now;
            return false;
        }
        return !wait.reported && now - wait.sinceNanos >= REPORT_AFTER_NANOS;
    }

    /// Whether the calling thread has been reported in its current wait (tests).
    ///
    /// @return `true` once reported, until the next reset or work
    boolean reportedOnThisThread() {
        return waits.get().reported;
    }

    private void report(final long waitedMillis) {
        StringBuilder stack = new StringBuilder();
        for (final StackTraceElement frame : Thread.currentThread().getStackTrace()) {
            stack.append("\n\tat ").append(frame);
        }
        LOG.error("ARTIO ENGINE WAITING: engine '{}', thread '{}', has waited {} ms (an archive recording that "
                        + "does not appear, or a framer that does not close). Its sessions cannot log on until "
                        + "the wait ends. Stack:{}\nMedia-driver counters (a publication or image with no "
                        + "recording for its session is what it waits for):\n{}",
                engineName, Thread.currentThread().getName(), waitedMillis, stack,
                DriverCounters.describe(aeronDirectory.get()));
    }
}
