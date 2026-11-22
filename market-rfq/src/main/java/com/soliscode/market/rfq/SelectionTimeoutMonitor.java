/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.PriorityQueue;

import com.soliscode.market.api.VenueClock;

/// Arms a per-RFQ timer on entering `QUOTES_PRESENTED` state.
///
/// When `selection-timeout-seconds > 0` and the timer fires,
/// submits a synthetic `SELECTION_TIMEOUT` command via
/// `RfqTimerCommandPublisher`. The `RfqProcessor` state machine
/// transitions to `EXPIRED` if it is still in `QUOTES_PRESENTED`
/// at that point.
///
/// Thread safety: called from the RFQ timer thread only.
public class SelectionTimeoutMonitor {

    /// The venue clock (T-0218).
    private final VenueClock clock;

    private final RfqTimerCommandPublisher timerPublisher;
    private final long selectionTimeoutMs;
    private final PriorityQueue<TimeoutEntry> timeoutQueue;

    /// Creates a monitor with the given timeout.
    ///
    /// @param timerPublisherArg publisher for synthetic timer commands
    /// @param selectionTimeoutSeconds timeout in seconds (0 disables)
    public SelectionTimeoutMonitor(final RfqTimerCommandPublisher timerPublisherArg,
                                   final int selectionTimeoutSeconds) {
        this(timerPublisherArg, selectionTimeoutSeconds, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param timerPublisherArg see the constructor without a clock
    /// @param selectionTimeoutSeconds see the constructor without a clock
    /// @param clockArg the venue clock
    public SelectionTimeoutMonitor(final RfqTimerCommandPublisher timerPublisherArg,
                                   final int selectionTimeoutSeconds,
                                   final VenueClock clockArg) {
        this.timerPublisher = timerPublisherArg;
        this.selectionTimeoutMs = (long) selectionTimeoutSeconds * 1000;
        this.timeoutQueue = new PriorityQueue<>();
        this.clock = clockArg;
    }

    /// Returns whether selection timeout is enabled.
    ///
    /// @return `true` if timeout is positive
    public boolean isEnabled() {
        return selectionTimeoutMs > 0;
    }

    /// T-0357: the venue's selection timeout, in milliseconds; 0 when none.
    ///
    /// @return the timeout
    public long timeoutMs() {
        return selectionTimeoutMs;
    }

    /// T-0357 (Feature 011 design "Counters"): arms a selection timeout of `timeoutMs` for the RFQ's
    /// selection generation `generation`, which the timer's command carries.
    ///
    /// @param rfqId the RFQ identifier
    /// @param timeoutMs the timeout; 0 or less arms none
    /// @param generation the RFQ's selection generation
    public void arm(final long rfqId, final long timeoutMs, final long generation) {
        if (timeoutMs <= 0) {
            return;
        }
        long deadline = clock.millis() + timeoutMs;
        timeoutQueue.add(new TimeoutEntry(deadline, rfqId));
        timerPublisher.scheduleSelectionTimeout(rfqId, deadline, generation);
    }

    /// Arms a selection timeout for the given RFQ. Called when the window closes
    /// (transition to QUOTES_PRESENTED).
    ///
    /// @param rfqId the RFQ identifier
    public void arm(final long rfqId) {
        if (selectionTimeoutMs <= 0) {
            return;
        }
        long deadline = clock.millis() + selectionTimeoutMs;
        timeoutQueue.add(new TimeoutEntry(deadline, rfqId));
        timerPublisher.scheduleSelectionTimeout(rfqId, deadline);
    }

    /// T-0355 (Feature 011 Rule LS-4): arms the selection timeout of a line of an RFQ list, which has
    /// its own (`market.rfq.list.selection-timeout-seconds`); none when it is 0 or less.
    ///
    /// @param rfqId the line's RFQ id
    /// @param timeoutMs the timeout in milliseconds
    public void arm(final long rfqId, final long timeoutMs) {
        if (timeoutMs <= 0) {
            return;
        }
        long deadline = clock.millis() + timeoutMs;
        timeoutQueue.add(new TimeoutEntry(deadline, rfqId));
        timerPublisher.scheduleSelectionTimeout(rfqId, deadline);
    }

    /// Cancels a pending selection timeout (RFQ reached terminal state).
    ///
    /// @param rfqId the RFQ identifier
    public void cancel(final long rfqId) {
        timeoutQueue.removeIf(e -> e.rfqId() == rfqId);
    }

    private record TimeoutEntry(long deadlineMs, long rfqId)
            implements Comparable<TimeoutEntry> {
        @Override
        public int compareTo(final TimeoutEntry o) {
            return Long.compare(deadlineMs, o.deadlineMs);
        }
    }
}
