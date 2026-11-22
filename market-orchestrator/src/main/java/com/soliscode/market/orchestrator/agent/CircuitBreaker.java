/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.orchestrator.agent;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;

/// Sliding-window circuit-breaker per Rule AGT-2.
///
/// Each role gets its own breaker. The breaker tracks recent failure
/// timestamps; when `>= failureThreshold` failures land within
/// `windowDuration`, the breaker opens. Opened breakers reject further
/// auto-restart attempts until [#reset()] is called (typically by
/// operator action via the orchestrator CLI's `restart --force`).
///
/// Thread safety: all methods are synchronized — failure recording and
/// open/closed checks may be invoked from the supervisor thread and the
/// status-report thread concurrently.
public final class CircuitBreaker {

    private final int failureThreshold;
    private final Duration windowDuration;
    private final Deque<Long> failureTimestampsNs = new ArrayDeque<>();
    private boolean open = false;

    /// Creates a breaker that opens after a number of failures within a window.
    ///
    /// @param failureThresholdArg failures within the window that open the breaker (must be >= 1)
    /// @param windowDurationArg the sliding window over which failures are counted (must be positive)
    public CircuitBreaker(final int failureThresholdArg, final Duration windowDurationArg) {
        if (failureThresholdArg < 1) {
            throw new IllegalArgumentException("failureThreshold must be >= 1");
        }
        if (windowDurationArg == null || windowDurationArg.isNegative() || windowDurationArg.isZero()) {
            throw new IllegalArgumentException("windowDuration must be positive");
        }
        this.failureThreshold = failureThresholdArg;
        this.windowDuration = windowDurationArg;
    }

    /// Records a failure at the current `System.nanoTime()`. Returns
    /// `true` if the breaker is now open as a result.
    ///
    /// @return `true` if recording this failure opened the breaker
    public synchronized boolean recordFailure() {
        return recordFailureAt(System.nanoTime());
    }

    /// Test-visible variant accepting an explicit timestamp.
    synchronized boolean recordFailureAt(final long nowNs) {
        evictExpired(nowNs);
        failureTimestampsNs.addLast(nowNs);
        if (failureTimestampsNs.size() >= failureThreshold) {
            open = true;
        }
        return open;
    }

    /// Returns true if the breaker is currently open. Open breakers stay
    /// open until [#reset()] is called.
    ///
    /// @return `true` if the breaker is currently open
    public synchronized boolean isOpen() {
        return open;
    }

    /// Resets the breaker to closed and clears the failure history.
    /// Called by the operator via `restart --force` per Rule AGT-2.
    public synchronized void reset() {
        failureTimestampsNs.clear();
        open = false;
    }

    /// Returns the current count of failures still within the window.
    /// Exposed for the agent's status report and for tests.
    ///
    /// @return the number of recorded failures still within the window
    public synchronized int currentFailureCount() {
        evictExpired(System.nanoTime());
        return failureTimestampsNs.size();
    }

    private void evictExpired(final long nowNs) {
        long cutoff = nowNs - windowDuration.toNanos();
        while (!failureTimestampsNs.isEmpty() && failureTimestampsNs.peekFirst() < cutoff) {
            failureTimestampsNs.removeFirst();
        }
    }
}
