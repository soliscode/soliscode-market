package com.soliscode.market.rfq;

import java.util.PriorityQueue;

import com.soliscode.market.api.VenueClock;

/// Arms a per-RFQ timer on entering `NEGOTIATING` state.
///
/// When `negotiation-timeout-seconds > 0` and the timer fires,
/// submits a synthetic `NEGOTIATION_TIMEOUT` command via
/// `RfqTimerCommandPublisher`. The `RfqProcessor` state machine
/// transitions to `EXPIRED` if it is still in `NEGOTIATING`
/// at that point.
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
        if (negotiationTimeoutMs <= 0) {
            return;
        }
        long deadline = clock.millis() + negotiationTimeoutMs;
        timeoutQueue.add(new TimeoutEntry(deadline, rfqId));
        timerPublisher.scheduleNegotiationTimeout(rfqId, deadline);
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
