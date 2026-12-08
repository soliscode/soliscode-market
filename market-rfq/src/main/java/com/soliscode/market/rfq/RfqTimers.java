/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

/// ADR 066 (T-0614, section 2): what the RFQ engine calls to arm its deadlines. Each expiry comes back to the
/// engine as a [TimerExpiryCommand] carrying its deadline, which the engine applies only when it matches a
/// deadline the RFQ still holds (ADR 065 section 2). In Topology A the timer thread and its queue
/// ([RfqTimerCommandPublisher]); on a cluster the cluster's timers, keyed by what they are for
/// ([KeyedRfqTimers]).
///
/// Thread safety: called from the engine's thread only.
public interface RfqTimers {

    /// The timer type of a quote window's close.
    int WINDOW = 1;
    /// The timer type of a quote's expiry.
    int QUOTE_EXPIRY = 2;
    /// The timer type of a selection timeout.
    int SELECTION = 3;
    /// The timer type of a counter's reply window.
    int NEGOTIATION = 4;
    /// The timer type of a risk check's answer timeout.
    int RISK = 5;

    /// Arms an RFQ's quote window close.
    ///
    /// @param rfqId the RFQ
    /// @param deadlineEpochMs the deadline, epoch ms
    void scheduleWindowExpiry(long rfqId, long deadlineEpochMs);

    /// Arms the expiry of a dealer's live quote on an RFQ (its one live quote there).
    ///
    /// @param rfqId the RFQ
    /// @param quoteId the quote
    /// @param dealer the dealer, by its RFQ participant number
    /// @param deadlineEpochMs the deadline, epoch ms
    void scheduleQuoteExpiry(long rfqId, long quoteId, int dealer, long deadlineEpochMs);

    /// Arms an RFQ's selection timeout for its selection generation.
    ///
    /// @param rfqId the RFQ
    /// @param deadlineEpochMs the deadline, epoch ms
    /// @param generation the selection generation
    void scheduleSelectionTimeout(long rfqId, long deadlineEpochMs, long generation);

    /// Arms a counter's reply window.
    ///
    /// @param rfqId the RFQ
    /// @param deadlineEpochMs the deadline, epoch ms
    /// @param quoteId the countered quote
    void scheduleNegotiationTimeout(long rfqId, long deadlineEpochMs, long quoteId);

    /// Arms a risk check's answer timeout.
    ///
    /// @param rfqId the RFQ
    /// @param deadlineEpochMs the deadline, epoch ms
    /// @param checkId the check
    void scheduleRiskTimeout(long rfqId, long deadlineEpochMs, long checkId);

    /// The RFQ has ended (every way it can end): its timers may be cancelled. Topology A's are not: a stale
    /// expiry is passed over.
    ///
    /// @param rfqId the RFQ
    default void rfqEnded(final long rfqId) {
        // nothing to cancel
    }
}
