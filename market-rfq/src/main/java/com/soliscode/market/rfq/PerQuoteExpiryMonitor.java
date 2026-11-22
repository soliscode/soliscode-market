/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.PriorityQueue;

/// Monitors per-quote expiry timers on the RFQ timer thread.
///
/// Maintains a `PriorityQueue` keyed by absolute epoch-millisecond
/// deadlines. When a quote's `ValidUntilTime` elapses, fires a
/// `QUOTE_EXPIRED` synthetic command via `RfqTimerCommandPublisher`.
///
/// Thread safety: called from the RFQ timer thread only.
public class PerQuoteExpiryMonitor {

    private final RfqTimerCommandPublisher timerPublisher;
    private final PriorityQueue<QuoteExpiry> expiryQueue;

    /// Creates a monitor backed by the given timer publisher.
    ///
    /// @param timerPublisherArg publisher for synthetic timer commands
    public PerQuoteExpiryMonitor(final RfqTimerCommandPublisher timerPublisherArg) {
        this.timerPublisher = timerPublisherArg;
        this.expiryQueue = new PriorityQueue<>();
    }

    /// Arms a per-quote expiry timer.
    ///
    /// @param rfqId the RFQ identifier
    /// @param quoteId the quote identifier
    /// @param validUntilEpochMs absolute expiry time in epoch milliseconds
    public void schedule(final long rfqId, final long quoteId, final long validUntilEpochMs) {
        if (validUntilEpochMs != Long.MAX_VALUE && validUntilEpochMs > 0) {
            expiryQueue.add(new QuoteExpiry(validUntilEpochMs, rfqId, quoteId));
            timerPublisher.scheduleQuoteExpiry(rfqId, quoteId, validUntilEpochMs);
        }
    }

    /// Called by the timer thread. Fires all expired quote timers.
    ///
    /// @param currentTimeMs current time in epoch milliseconds
    public void checkExpiry(final long currentTimeMs) {
        while (!expiryQueue.isEmpty()
                && expiryQueue.peek().deadlineMs() <= currentTimeMs) {
            expiryQueue.poll();
            // Timer command already scheduled via timerPublisher.scheduleQuoteExpiry()
        }
    }

    private record QuoteExpiry(long deadlineMs, long rfqId, long quoteId)
            implements Comparable<QuoteExpiry> {
        @Override
        public int compareTo(final QuoteExpiry o) {
            return Long.compare(deadlineMs, o.deadlineMs);
        }
    }
}
