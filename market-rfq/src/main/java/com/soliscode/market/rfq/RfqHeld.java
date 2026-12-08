/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqWindowType;

/// ADR 065 (T-0310): what an RFQ holds from its open beside its terms: the quote window it opened under (from
/// its entry's facts), the venue settings that act on an open RFQ (captured at open, so that an RFQ living
/// across a start keeps them), and the deadlines it holds beside its window's and each quote's (the selection
/// deadline with its generation, the reply window's with its countered quote). One per processor, cleared
/// with it.
///
/// Thread safety: the RFQ consumer thread only.
public final class RfqHeld {

    private @Nullable RfqWindowType windowType;
    private long windowDurationMs;
    private int windowMinDealers = 1;
    private boolean allowNegotiation;
    private boolean allowQuoteUpdate = true;
    private long selectionTimeoutMs;
    private boolean withdrawOnDealerLimit;
    private @Nullable QuoteSelector quoteSelector;
    private long selectionDeadlineMs;
    private long negotiationDeadlineMs;

    RfqHeld() {
    }

    /// The window the RFQ opened under.
    ///
    /// @param type its type, `null` for the window manager's own strategy
    /// @param durationMs its duration, ms
    /// @param minDealers the quotes a MIN_DEALER window waits for
    void window(final @Nullable RfqWindowType type, final long durationMs, final int minDealers) {
        this.windowType = type;
        this.windowDurationMs = durationMs;
        this.windowMinDealers = minDealers;
    }

    /// The venue settings that act on the open RFQ, captured at its open.
    ///
    /// @param negotiation whether a counter is allowed (`market.rfq.allow-negotiation`)
    /// @param quoteUpdate whether a dealer may revise its quote (`market.rfq.allow-dealer-quote-update`)
    /// @param selectionTimeout the selection timeout, ms (0: none)
    /// @param withdrawOnLimit whether a dealer-limit refusal withdraws the quote
    /// @param selector the quote selector the venue ranks by
    public void capture(final boolean negotiation, final boolean quoteUpdate, final long selectionTimeout,
                        final boolean withdrawOnLimit, final QuoteSelector selector) {
        this.allowNegotiation = negotiation;
        this.allowQuoteUpdate = quoteUpdate;
        this.selectionTimeoutMs = selectionTimeout;
        this.withdrawOnDealerLimit = withdrawOnLimit;
        this.quoteSelector = selector;
    }

    /// The window type the RFQ opened under, `null` when it holds none.
    ///
    /// @return the type, or `null`
    public @Nullable RfqWindowType windowType() {
        return windowType;
    }

    /// The window's duration, ms.
    ///
    /// @return the duration
    public long windowDurationMs() {
        return windowDurationMs;
    }

    /// The quotes a MIN_DEALER window waits for.
    ///
    /// @return the count
    public int windowMinDealers() {
        return windowMinDealers;
    }

    /// Whether a counter is allowed on the RFQ.
    ///
    /// @return `true` when allowed
    public boolean allowsNegotiation() {
        return allowNegotiation;
    }

    /// Whether a dealer may revise its quote on the RFQ.
    ///
    /// @return `true` when allowed
    public boolean allowsQuoteUpdate() {
        return allowQuoteUpdate;
    }

    /// The selection timeout the RFQ opened under, ms; 0 for none.
    ///
    /// @return the timeout
    public long selectionTimeoutMs() {
        return selectionTimeoutMs;
    }

    /// Whether a dealer-limit refusal withdraws the quote, as captured at the open.
    ///
    /// @return `true` to withdraw
    public boolean withdrawOnDealerLimit() {
        return withdrawOnDealerLimit;
    }

    /// The quote selector the RFQ opened under, or `null` when none was captured.
    ///
    /// @return the selector, or `null`
    public @Nullable QuoteSelector selector() {
        return quoteSelector;
    }

    /// The selection deadline the RFQ holds, epoch ms; 0 when none.
    ///
    /// @return the deadline, or 0
    public long selectionDeadlineMs() {
        return selectionDeadlineMs;
    }

    /// Sets the selection deadline armed for the current selection generation.
    ///
    /// @param deadlineMs the deadline, epoch ms
    public void selectionDeadlineMs(final long deadlineMs) {
        this.selectionDeadlineMs = deadlineMs;
    }

    /// The reply window's deadline the RFQ holds, epoch ms; 0 when none.
    ///
    /// @return the deadline, or 0
    public long negotiationDeadlineMs() {
        return negotiationDeadlineMs;
    }

    /// Sets the reply window's deadline armed for the outstanding counter.
    ///
    /// @param deadlineMs the deadline, epoch ms
    public void negotiationDeadlineMs(final long deadlineMs) {
        this.negotiationDeadlineMs = deadlineMs;
    }

    /// ADR 066 (T-0614, section 4): sets everything the RFQ holds, from the engine's snapshot.
    ///
    /// @param type the window type, or `null`
    /// @param durationMs the window's duration, ms
    /// @param minDealers the quotes a MIN_DEALER window waits for
    /// @param negotiation whether a counter is allowed
    /// @param quoteUpdate whether a dealer may revise its quote
    /// @param selectionTimeout the selection timeout, ms
    /// @param withdrawOnLimit whether a dealer-limit refusal withdraws the quote
    /// @param selector the quote selector, or `null`
    /// @param selectionDeadline the selection deadline, or 0
    /// @param negotiationDeadline the reply window's deadline, or 0
    void restore(final @Nullable RfqWindowType type, final long durationMs, final int minDealers,
                 final boolean negotiation, final boolean quoteUpdate, final long selectionTimeout,
                 final boolean withdrawOnLimit, final @Nullable QuoteSelector selector, final long selectionDeadline,
                 final long negotiationDeadline) {
        window(type, durationMs, minDealers);
        this.allowNegotiation = negotiation;
        this.allowQuoteUpdate = quoteUpdate;
        this.selectionTimeoutMs = selectionTimeout;
        this.withdrawOnDealerLimit = withdrawOnLimit;
        this.quoteSelector = selector;
        this.selectionDeadlineMs = selectionDeadline;
        this.negotiationDeadlineMs = negotiationDeadline;
    }

    /// Clears everything, with the processor.
    void reset() {
        this.windowType = null;
        this.windowDurationMs = 0L;
        this.windowMinDealers = 1;
        this.allowNegotiation = false;
        this.allowQuoteUpdate = true;
        this.selectionTimeoutMs = 0L;
        this.withdrawOnDealerLimit = false;
        this.quoteSelector = null;
        this.selectionDeadlineMs = 0L;
        this.negotiationDeadlineMs = 0L;
    }

    /// ADR 065 (T-0310): what the RFQ holds (its selector only as held or not); the tests' replay check
    /// compares it.
    @Override
    public String toString() {
        return "window=" + windowType + '/' + windowDurationMs + '/' + windowMinDealers + " negotiation="
            + allowNegotiation + " update=" + allowQuoteUpdate + " selectionTimeout=" + selectionTimeoutMs
            + " withdraw=" + withdrawOnDealerLimit + " selector=" + (quoteSelector != null)
            + " deadlines=" + selectionDeadlineMs + '/' + negotiationDeadlineMs;
    }
}
