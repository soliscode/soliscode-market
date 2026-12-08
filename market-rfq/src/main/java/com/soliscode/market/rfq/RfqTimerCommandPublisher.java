/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.concurrent.PriorityBlockingQueue;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.Transport;

/// In the primary role, schedules timer events and submits synthetic
/// `RfqCommand` frames to the RFQ sequencer when timers fire.
///
/// Timer deadlines are recorded as absolute epoch-millisecond timestamps.
/// The timer thread fires at the deadline, then this publisher submits the
/// synthetic command to the inbound transport (MPSC queue or sequencer).
///
/// In standby role, this publisher is replaced by `RfqTimerStateTracker`.
///
/// Thread safety: `scheduleWindowExpiry`, `scheduleQuoteExpiry`,
/// `scheduleSelectionTimeout`, and `scheduleNegotiationTimeout` are
/// called from the RFQ consumer thread. `fireExpired` is called from the
/// dedicated RFQ timer thread. Thread safety is provided by
/// `PriorityBlockingQueue` (lock-based concurrent priority queue) and
/// the MPSC transport queue. Phase F of `docs/implementation-gap-plan.md`
/// replaced the original non-thread-safe `PriorityQueue`.
public class RfqTimerCommandPublisher {

    /// ADR 065 (T-0310): the timer type of a risk check's answer timeout, [#scheduleRiskTimeout].
    static final int RISK_TIMEOUT = 5;

    private static final Logger LOG = LoggerFactory.getLogger(RfqTimerCommandPublisher.class);

    private final Transport<RfqCommand, RfqEvent> sequencerTransport;
    private final PriorityBlockingQueue<TimerEntry> timerQueue;
    /// ADR 065: due timers kept for a full queue (written by the timer thread only).
    private long kept;

    /// Creates a publisher that submits timer commands to the given transport.
    ///
    /// @param sequencerTransportArg the inbound transport for synthetic commands
    public RfqTimerCommandPublisher(final Transport<RfqCommand, RfqEvent> sequencerTransportArg) {
        this.sequencerTransport = sequencerTransportArg;
        this.timerQueue = new PriorityBlockingQueue<>();
    }

    /// Schedules a window-expiry timer for the given RFQ.
    ///
    /// @param rfqId the RFQ identifier
    /// @param deadlineEpochMs absolute deadline in epoch milliseconds
    public void scheduleWindowExpiry(final long rfqId, final long deadlineEpochMs) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, 0,
            1 /* TimerType.WINDOW_EXPIRED */));
    }

    /// Schedules a per-quote expiry timer.
    ///
    /// @param rfqId the RFQ identifier
    /// @param quoteId the quote identifier
    /// @param deadlineEpochMs absolute deadline in epoch milliseconds
    public void scheduleQuoteExpiry(final long rfqId, final long quoteId, final long deadlineEpochMs) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, quoteId,
            2 /* TimerType.QUOTE_EXPIRED */));
    }

    /// Schedules a selection-timeout timer.
    ///
    /// @param rfqId the RFQ identifier
    /// @param deadlineEpochMs absolute deadline in epoch milliseconds
    public void scheduleSelectionTimeout(final long rfqId, final long deadlineEpochMs) {
        scheduleSelectionTimeout(rfqId, deadlineEpochMs, 0L);
    }

    /// T-0357: schedules a selection-timeout timer of the RFQ's selection generation, which its command
    /// carries in its quote id: a timer of an older generation is stale ([RfqProcessor#onSelectionTimeout]).
    ///
    /// @param rfqId the RFQ identifier
    /// @param deadlineEpochMs absolute deadline in epoch milliseconds
    /// @param generation the RFQ's selection generation
    public void scheduleSelectionTimeout(final long rfqId, final long deadlineEpochMs, final long generation) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, generation,
            3 /* SELECTION_TIMEOUT */));
    }

    /// Schedules a negotiation-timeout timer.
    ///
    /// @param rfqId the RFQ identifier
    /// @param deadlineEpochMs absolute deadline in epoch milliseconds
    public void scheduleNegotiationTimeout(final long rfqId, final long deadlineEpochMs) {
        scheduleNegotiationTimeout(rfqId, deadlineEpochMs, 0L);
    }

    /// T-0357: schedules a counter's reply window, its command carrying the countered quote's id: a timer
    /// for a quote whose counter has ended is stale ([RfqProcessor#onNegotiationTimeout]).
    ///
    /// @param rfqId the RFQ identifier
    /// @param deadlineEpochMs absolute deadline in epoch milliseconds
    /// @param quoteId the countered quote
    public void scheduleNegotiationTimeout(final long rfqId, final long deadlineEpochMs, final long quoteId) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, quoteId,
            4 /* NEGOTIATION_TIMEOUT */));
    }

    /// ADR 065 (T-0310, section 6): schedules a risk check's answer timeout, its command carrying the check's
    /// id in the quote id: a timer for a check that is no longer pending is stale.
    ///
    /// @param rfqId the RFQ identifier
    /// @param deadlineEpochMs absolute deadline in epoch milliseconds
    /// @param checkId the check
    public void scheduleRiskTimeout(final long rfqId, final long deadlineEpochMs, final long checkId) {
        timerQueue.add(new TimerEntry(deadlineEpochMs, rfqId, checkId, RISK_TIMEOUT));
    }

    /// T-0361: the timers queued and not yet fired; for tests.
    ///
    /// @return the queue's size
    int pendingTimerCount() {
        return timerQueue.size();
    }

    /// Called by the timer thread. Fires all expired timers.
    ///
    /// @param currentTimeMs current time in epoch milliseconds
    public void fireExpired(final long currentTimeMs) {
        fireExpired(currentTimeMs, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    /// Fires the timers due by `currentTimeMs`, earliest first, at most `maxTimers` of them and of those at
    /// most `maxQuoteExpiries` quote expiries (T-0304), so that a burst does not flood the engine's queue.
    ///
    /// ADR 065 (T-0310): each timer command carries its deadline ([RfqCommand#expireTimeMs]). A due timer
    /// is never dropped: when the engine's queue is full it is kept, and offered again at the next pass, in
    /// deadline order; this pass stops there and never blocks on the queue.
    ///
    /// @param currentTimeMs the venue's time, epoch ms
    /// @param maxTimers the most timers fired
    /// @param maxQuoteExpiries the most quote expiries among them
    /// @return how many were fired
    public int fireExpired(final long currentTimeMs, final int maxTimers, final int maxQuoteExpiries) {
        int fired = 0;
        int quoteExpiries = 0;
        while (fired < maxTimers) {
            TimerEntry head = timerQueue.peek();
            if (head == null || head.deadlineMs() > currentTimeMs) {
                break;
            }
            boolean quoteExpiry = head.timerType() == 2 /* QUOTE_EXPIRED */;
            if (quoteExpiry && quoteExpiries >= maxQuoteExpiries) {
                break;
            }
            TimerEntry entry = timerQueue.poll();
            if (entry == null) {
                break;
            }
            if (!submitTimerCommand(entry)) {
                timerQueue.add(entry); // ADR 065: kept, and offered again at the next pass
                kept++;
                break;
            }
            fired++;
            if (entry.timerType() == 2 /* QUOTE_EXPIRED */) {
                quoteExpiries++;
            }
        }
        return fired;
    }

    /// ADR 065: how many times a due timer was kept for a full queue; for tests and monitoring.
    ///
    /// @return the count
    public long keptForFullQueue() {
        return kept;
    }

    private boolean submitTimerCommand(final TimerEntry entry) {
        SyntheticTimerCommand cmd = new SyntheticTimerCommand(entry.rfqId(),
            entry.quoteId(), entry.timerType(), entry.deadlineMs());
        boolean sent = sequencerTransport.send(cmd);
        if (!sent) {
            LOG.debug("Timer command kept for a full queue: rfqId={} timerType={}", entry.rfqId(), entry.timerType());
        }
        return sent;
    }

    private record TimerEntry(long deadlineMs, long rfqId, long quoteId,
                              int timerType) implements Comparable<TimerEntry> {
        @Override
        public int compareTo(final TimerEntry o) {
            int byDeadline = Long.compare(deadlineMs, o.deadlineMs);
            return byDeadline != 0 ? byDeadline : Integer.compare(timerType, o.timerType);
        }
    }

    /// Synthetic RfqCommand carrying only timer-relevant fields.
    private record SyntheticTimerCommand(
            long rfqId,
            long quoteId,
            int timerType,
            long expireTimeMs) implements RfqCommand {

        @Override public int commandType()  { return 5; /* TIMER_EXPIRY */ }
        @Override public int sessionId()    { return 0; }
        @Override public int side()         { return 0; }
        @Override public int quoteType()    { return 0; }
        @Override public int instrumentId() { return 0; }
        @Override public long bidPrice()    { return 0; }
        @Override public long askPrice()    { return 0; }
        @Override public long bidQuantity() { return 0; }
        @Override public long askQuantity() { return 0; }
        @Override public long quantity()    { return 0; }
    }
}
