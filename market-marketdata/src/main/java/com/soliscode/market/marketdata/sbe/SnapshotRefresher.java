/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.marketdata.sbe;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.BookChanged;
import com.soliscode.market.marketdata.spi.MdSbeFormatPlugin;
import com.soliscode.market.marketdata.spi.MdSbeSnapshotProvider;

/// T-0099 N5 — periodic snapshot refresh service for the F-037 SBE feed.
///
/// Runs on its own dedicated thread. Every {@code refreshInterval},
/// iterates the configured instrument set and asks the
/// {@link MdSbeSnapshotProvider} for each instrument's current book; if the
/// provider returns a non-null `BookChanged`, invokes
/// {@link MdSbeFormatPlugin#onSnapshotRefresh(BookChanged)} which encodes
/// + publishes to the plugin's snapshot channel.
///
/// **Burst-then-sleep pacing.** Each cycle iterates all instruments as
/// fast as possible, then parks until the next interval. For N≈100
/// instruments and a typical encoder cost of ~10µs, the burst is ~1ms —
/// negligible against the 30s default interval.
///
/// **Skip semantics.** Instruments for which `MdSbeSnapshotProvider` returns
/// null (no data yet / seq-lock retry cap exhausted) are silently
/// skipped within the cycle — the next cycle will retry. The
/// {@code DepthCacheSnapshotProvider} already logs cap-exhaustion at
/// WARN, so this layer stays quiet.
///
/// **Lifecycle.** Spring-managed: `@PostConstruct` calls {@link #start},
/// `@PreDestroy` calls {@link #stop}. {@link #stop} interrupts the
/// running thread and waits up to a small grace period for it to exit.
public final class SnapshotRefresher {

    /// Grace period (ms) that {@link #stop} waits for the refresh thread
    /// to exit after being interrupted.
    public static final long STOP_GRACE_MILLIS = 2_000L;

    private static final Logger LOG = LoggerFactory.getLogger(SnapshotRefresher.class);

    private final MdSbeFormatPlugin plugin;
    private final MdSbeSnapshotProvider snapshotProvider;
    private final int[] instrumentIds;
    private final Duration refreshInterval;
    private final String threadName;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong cyclesCompleted = new AtomicLong();
    private final AtomicLong snapshotsPublished = new AtomicLong();
    private final AtomicLong snapshotsSkipped = new AtomicLong();
    private @Nullable Thread thread;

    /// Creates a refresher with the default thread name "md-snapshot-refresher".
    ///
    /// @param pluginArg the plugin whose `onSnapshotRefresh` is invoked
    /// @param snapshotProviderArg source of current per-instrument book state
    /// @param instrumentIdsArg snapshot of registered instrument ids (taken
    ///                         once at construction; static for the
    ///                         lifetime of the refresher)
    /// @param refreshIntervalArg time between cycle starts; must be
    ///                           strictly positive
    public SnapshotRefresher(final MdSbeFormatPlugin pluginArg,
                              final MdSbeSnapshotProvider snapshotProviderArg,
                              final int[] instrumentIdsArg,
                              final Duration refreshIntervalArg) {
        this(pluginArg, snapshotProviderArg, instrumentIdsArg, refreshIntervalArg,
                "md-snapshot-refresher");
    }

    /// Creates a refresher with an explicit thread name (useful for tests).
    ///
    /// @param pluginArg the plugin
    /// @param snapshotProviderArg snapshot source
    /// @param instrumentIdsArg instrument ids to iterate (defensive copy taken)
    /// @param refreshIntervalArg cycle interval; must be strictly positive
    /// @param threadNameArg refresh-thread name
    public SnapshotRefresher(final MdSbeFormatPlugin pluginArg,
                              final MdSbeSnapshotProvider snapshotProviderArg,
                              final int[] instrumentIdsArg,
                              final Duration refreshIntervalArg,
                              final String threadNameArg) {
        this.plugin = Objects.requireNonNull(pluginArg, "plugin");
        this.snapshotProvider = Objects.requireNonNull(snapshotProviderArg, "snapshotProvider");
        Objects.requireNonNull(instrumentIdsArg, "instrumentIds");
        Objects.requireNonNull(refreshIntervalArg, "refreshInterval");
        if (refreshIntervalArg.isZero() || refreshIntervalArg.isNegative()) {
            throw new IllegalArgumentException(
                    "refreshInterval must be strictly positive: " + refreshIntervalArg);
        }
        this.instrumentIds = instrumentIdsArg.clone();
        this.refreshInterval = refreshIntervalArg;
        this.threadName = Objects.requireNonNull(threadNameArg, "threadName");
    }

    /// Starts the refresh thread. Idempotent — a second call is a no-op.
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(this::run, threadName);
        t.setDaemon(true);
        this.thread = t;
        t.start();
        LOG.info("SnapshotRefresher started: instruments={} interval={}",
                instrumentIds.length, refreshInterval);
    }

    /// Signals the refresh thread to exit and waits up to
    /// {@link #STOP_GRACE_MILLIS} for it. Idempotent.
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        Thread t = this.thread;
        if (t != null) {
            t.interrupt();
            try {
                t.join(STOP_GRACE_MILLIS);
            } catch (final InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (t.isAlive()) {
                LOG.warn("SnapshotRefresher thread did not exit within {} ms",
                        STOP_GRACE_MILLIS);
            }
        }
        LOG.info("SnapshotRefresher stopped: cycles={} published={} skipped={}",
                cyclesCompleted.get(), snapshotsPublished.get(), snapshotsSkipped.get());
    }

    /// Whether the refresh thread is currently running.
    ///
    /// @return true if the refresh thread is currently running
    public boolean isRunning() {
        return running.get();
    }

    /// Number of full refresh cycles completed since start. Test +
    /// metric visibility.
    ///
    /// @return the count of completed refresh cycles since start
    public long cyclesCompleted() {
        return cyclesCompleted.get();
    }

    /// Number of successful snapshot publishes since start (sum across
    /// all cycles, all instruments).
    ///
    /// @return the count of snapshots published since start
    public long snapshotsPublished() {
        return snapshotsPublished.get();
    }

    /// Number of skipped instruments since start (provider returned
    /// null — typically "no data yet" or seq-lock cap exhaustion).
    ///
    /// @return the count of skipped instruments since start
    public long snapshotsSkipped() {
        return snapshotsSkipped.get();
    }

    private void run() {
        long intervalNanos = refreshInterval.toNanos();
        long nextDeadline = System.nanoTime() + intervalNanos;
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            refreshCycle();
            cyclesCompleted.incrementAndGet();

            long now = System.nanoTime();
            long sleepNanos = nextDeadline - now;
            if (sleepNanos > 0) {
                LockSupport.parkNanos(sleepNanos);
            }
            // Re-anchor the next deadline even if the cycle ran long, so
            // we don't accumulate drift. If we're already past the next
            // deadline, fire immediately.
            nextDeadline = Math.max(nextDeadline + intervalNanos, System.nanoTime());
        }
    }

    private void refreshCycle() {
        for (int i = 0; i < instrumentIds.length; i++) {
            int instrumentId = instrumentIds[i];
            BookChanged snapshot = snapshotProvider.bookChangedFor(instrumentId);
            if (snapshot == null) {
                snapshotsSkipped.incrementAndGet();
                continue;
            }
            try {
                plugin.onSnapshotRefresh(snapshot);
                snapshotsPublished.incrementAndGet();
            } catch (final RuntimeException e) {
                LOG.warn("SnapshotRefresher: plugin {} v{} threw on instrumentId={}; "
                        + "continuing with next instrument",
                        plugin.formatId(), plugin.schemaVersion(), instrumentId, e);
            }
        }
    }
}
