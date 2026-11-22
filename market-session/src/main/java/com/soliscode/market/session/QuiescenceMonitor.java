/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RealTime;

/// Tracks conditions for planned-update quiescence gating.
///
/// Quiescence requires all three conditions to hold for `minQuietSeconds`:
///
///   - Zero new `MatchingCommand`s submitted to the sequencer
///   - Zero active non-terminal RFQ sessions
///   - All per-session outbound `MatchingEvent` queues empty
///
///
///
/// Thread safety: `.recordCommandSubmitted()` may be called from multiple session threads;
/// uses `AtomicLong`. The monitor thread reads conditions periodically.
public final class QuiescenceMonitor implements Runnable {

    private static final Logger LOG = LoggerFactory.getLogger(QuiescenceMonitor.class);
    private static final long CHECK_INTERVAL_MS = 500L;

    /// Action to take when the quiescence wait exceeds the maximum.
    public enum TimeoutAction {
        /// Log an alert but continue waiting.
        ALERT,
        /// Force the quiescence callback immediately.
        FORCE
    }

    private final int minQuietSeconds;
    private final int maxWaitSeconds;
    private final TimeoutAction timeoutAction;

    /// Condition suppliers injected by market-app.
    private final LongSupplier activeRfqCountSupplier;
    private final LongSupplier outboundQueueDepthSupplier;

    /// Command submission counter — reset periodically to detect quiescence.
    private final AtomicLong commandCounter = new AtomicLong(0);
    private long lastCommandCount = 0;

    /// Set to true when quiescence is achieved.
    private volatile boolean quiescent = false;
    private volatile boolean running = true;

    /// Callback invoked when quiescence is achieved.
    private final Runnable onQuiescence;

    /// Creates a quiescence monitor with the given parameters.
    ///
    /// @param minQuietSecondsArg minimum quiet duration in seconds
    /// @param maxWaitSecondsArg maximum wait before timeout action
    /// @param timeoutActionArg action on timeout (ALERT or FORCE)
    /// @param activeRfqCountSupplierArg supplies active RFQ count
    /// @param outboundQueueDepthSupplierArg supplies queue depth
    /// @param onQuiescenceArg callback when quiescence is achieved
    public QuiescenceMonitor(
            final int minQuietSecondsArg,
            final int maxWaitSecondsArg,
            final TimeoutAction timeoutActionArg,
            final LongSupplier activeRfqCountSupplierArg,
            final LongSupplier outboundQueueDepthSupplierArg,
            final Runnable onQuiescenceArg) {
        this.minQuietSeconds = minQuietSecondsArg;
        this.maxWaitSeconds = maxWaitSecondsArg;
        this.timeoutAction = timeoutActionArg;
        this.activeRfqCountSupplier = activeRfqCountSupplierArg;
        this.outboundQueueDepthSupplier = outboundQueueDepthSupplierArg;
        this.onQuiescence = onQuiescenceArg;
    }

    /// Records a command submission. Called from session threads (T1).
    public void recordCommandSubmitted() {
        commandCounter.incrementAndGet();
    }

    @Override
    public void run() {
        long quietStart = -1L;
        long monitorStart = RealTime.millis();

        while (running) {
            LockSupport.parkNanos(CHECK_INTERVAL_MS * 1_000_000L);

            long nowMs = RealTime.millis();

            // Check max-wait timeout
            if (maxWaitSeconds > 0) {
                long elapsedSec = (nowMs - monitorStart) / 1000L;
                if (elapsedSec >= maxWaitSeconds) {
                    if (timeoutAction == TimeoutAction.FORCE) {
                        LOG.warn("Quiescence max-wait ({} s) exceeded — forcing shutdown", maxWaitSeconds);
                        onQuiescence.run();
                        return;
                    } else {
                        LOG.warn("Quiescence max-wait ({} s) exceeded in ALERT mode — continuing to wait",
                                maxWaitSeconds);
                    }
                }
            }

            // Check all quiescence conditions
            long currentCount = commandCounter.get();
            boolean noCommands = (currentCount == lastCommandCount);
            lastCommandCount = currentCount;

            long activeRfqs = activeRfqCountSupplier.getAsLong();
            long outboundDepth = outboundQueueDepthSupplier.getAsLong();

            boolean allQuiet = noCommands && activeRfqs == 0 && outboundDepth == 0;

            LOG.debug("Quiescence check: noCommands={} activeRfqs={} outboundDepth={}",
                      noCommands, activeRfqs, outboundDepth);

            if (allQuiet) {
                if (quietStart < 0) {
                    quietStart = nowMs;
                } else {
                    long quietSec = (nowMs - quietStart) / 1000L;
                    if (quietSec >= minQuietSeconds) {
                        LOG.info("Quiescence achieved after {} s of quiet", quietSec);
                        quiescent = true;
                        onQuiescence.run();
                        return;
                    }
                }
            } else {
                // reset quiet clock
                quietStart = -1L;
            }
        }
    }

    /// Returns `true` if quiescence has been achieved.
    /// @return `true` if quiescent
    public boolean isQuiescent() {
        return quiescent;
    }

    /// Stops the monitor thread.
    public void stop() {
        running = false;
    }
}
