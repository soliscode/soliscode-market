/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.PriorityQueue;

import com.soliscode.market.api.VenueClock;

/// Arms a per-RFQ timer on entering `NEGOTIATING` state.
///
/// When the timer fires it submits a synthetic `NEGOTIATION_TIMEOUT` command via
/// `RfqTimerCommandPublisher`, carrying the countered quote's id. T-0357 (Feature 011 design
/// "Counters"): the counter on that quote, if still outstanding, ends and the quote stands; the RFQ
/// stays open. The reply window is `negotiation-timeout-seconds`, else the RFQ's selection timeout.
///
/// Thread safety: called from the RFQ timer thread only.
public class NegotiationTimeoutMonitor {

    /// The venue clock (T-0218).
    private final VenueClock clock;

    private final RfqTimerCommandPublisher timerPublisher;
    private final long negotiationTimeoutMs;
    private final PriorityQueue<TimeoutEntry> timeoutQueue;

    /// Creates a monitor with the given timeout.
    ///
    /// @param timerPublisherArg publisher for synthetic timer commands
    /// @param negotiationTimeoutSeconds timeout in seconds (0 disables)
    public NegotiationTimeoutMonitor(final RfqTimerCommandPublisher timerPublisherArg,
                                     final int negotiationTimeoutSeconds) {
        this(timerPublisherArg, negotiationTimeoutSeconds, VenueClock.SYSTEM);
    }

    /// As the constructor without a clock, on the given venue clock (T-0218).
    ///
    /// @param timerPublisherArg see the constructor without a clock
    /// @param negotiationTimeoutSeconds see the constructor without a clock
    /// @param clockArg the venue clock
    public NegotiationTimeoutMonitor(final RfqTimerCommandPublisher timerPublisherArg,
                                     final int negotiationTimeoutSeconds,
                                     final VenueClock clockArg) {
        this.timerPublisher = timerPublisherArg;
        this.negotiationTimeoutMs = (long) negotiationTimeoutSeconds * 1000;
        this.timeoutQueue = new PriorityQueue<>();
        this.clock = clockArg;
    }

    /// Returns whether negotiation timeout is enabled.
    ///
    /// @return `true` if timeout is positive
    public boolean isEnabled() {
        return negotiationTimeoutMs > 0;
    }

    /// Arms a negotiation timeout for the given RFQ. Called on entering NEGOTIATING.
    ///
    /// @param rfqId the RFQ identifier
    public void arm(final long rfqId) {
        arm(rfqId, 0L, negotiationTimeoutMs);
    }

    /// T-0357: the venue's own reply window, in milliseconds; 0 when it falls back to the selection
    /// timeout.
    ///
    /// @return the timeout
    public long timeoutMs() {
        return negotiationTimeoutMs;
    }

    /// T-0357: arms a counter's reply window of `timeoutMs` on the countered quote.
    ///
    /// @param rfqId the RFQ identifier
    /// @param quoteId the countered quote, which the timer's command carries
    /// @param timeoutMs the reply window; 0 or less arms none
    public void arm(final long rfqId, final long quoteId, final long timeoutMs) {
        if (timeoutMs <= 0) {
            return;
        }
        long deadline = clock.millis() + timeoutMs;
        timeoutQueue.add(new TimeoutEntry(deadline, rfqId));
        timerPublisher.scheduleNegotiationTimeout(rfqId, deadline, quoteId);
    }

    /// Cancels a pending negotiation timeout (RFQ reached terminal state).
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
