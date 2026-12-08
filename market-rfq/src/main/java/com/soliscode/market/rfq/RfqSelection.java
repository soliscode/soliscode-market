/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.function.IntConsumer;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.RfqCommand;

/// ADR 065 (T-0310, section 6): an RFQ's selection while its risk check is pending. At a hit, a counter's
/// acceptance or an AUTO_BEST candidate the processor works out both legs and holds them here, with the
/// check's id once the engine has asked it; every later effect on the RFQ waits here, in log order, until the
/// check ends. One per processor, cleared with it; it allocates only for an effect that waits.
///
/// Thread safety: the RFQ consumer thread only.
final class RfqSelection {

    /// No selection is pending.
    static final int NONE = 0;
    /// The requester's hit or lift.
    static final int HIT = 1;
    /// The countered dealer's acceptance of a counter.
    static final int COUNTER = 2;
    /// An AUTO_BEST candidate.
    static final int AUTO_BEST = 3;

    /// An effect that waited: a dealer's quote update on the held quote ([Waiting#command], the dealer and
    /// the venue's quote id given it).
    static final int WAIT_QUOTE = 1;
    /// The held quote's cancel ([Waiting#participant], [Waiting#quoteId], whether a missing quote is told).
    static final int WAIT_CANCEL = 2;
    /// The held dealer's pass.
    static final int WAIT_DEALER_PASS = 3;
    /// The held dealer's disconnect, withdrawing its quote.
    static final int WAIT_DEALER_DOWN = 4;
    /// The requester's pass.
    static final int WAIT_REQUESTER_PASS = 5;
    /// The requester's disconnect (Rule DC-1).
    static final int WAIT_REQUESTER_DOWN = 6;
    /// The instrument closed or halted ([Waiting#text], the reason).
    static final int WAIT_CLOSED = 7;
    /// One of the RFQ's timers ([Waiting#command]).
    static final int WAIT_TIMER = 8;
    /// The held quote withdrawn by the venue: its dealer blocked by another check's answer.
    static final int WAIT_VENUE_WITHDRAW = 9;
    /// Quoting closed by a quote received (a FIRST_RESPONSE or MIN_DEALER window).
    static final int WAIT_WINDOW_CLOSE = 10;

    /// An effect that waits for the check, applied at its own logged time.
    ///
    /// @param kind one of the `WAIT_` codes
    /// @param timeMs its command's logged time
    /// @param command its command, or `null`
    /// @param participant the participant it is for, or 0
    /// @param quoteId the quote it names, or 0
    /// @param flag a missing quote told (a cancel)
    /// @param text a reason, or empty
    record Waiting(int kind, long timeMs, @Nullable RfqCommand command, int participant, long quoteId,
                   boolean flag, String text) { }

    private int kind;
    private long checkId;
    private boolean asked;
    private boolean deferred;
    private boolean beforeCut;
    private long deadlineMs;
    private long quoteId;
    private int dealer;
    private int dealerAccount;
    private long price;
    private long quantity;
    private int side;
    private long responseRef;
    private long dealerRef;
    private int refusalSide;
    private int requesterFirm;
    private int requesterAccount;
    private final ArrayDeque<Waiting> waiting = new ArrayDeque<>(4);
    /// AUTO_BEST: whether a search is under way, and per invited dealer's slot the quote it tried.
    private boolean searching;
    private long[] tried;

    /// Creates an empty selection.
    ///
    /// @param maxDealers the dealer slots of the processor
    RfqSelection(final int maxDealers) {
        this.tried = new long[maxDealers];
    }

    /// The requester's firm and account, from its request, for the check's record.
    ///
    /// @param firm the firm, 0 for none
    /// @param account the account, 0 for none
    void requester(final int firm, final int account) {
        this.requesterFirm = firm;
        this.requesterAccount = account;
    }

    /// Holds a trade while its check is pending.
    ///
    /// @param kindArg [#HIT], [#COUNTER] or [#AUTO_BEST]
    /// @param quote the quote traded
    /// @param priceArg the price
    /// @param quantityArg the quantity
    /// @param sideArg the side the requester takes, 0 buy or 1 sell
    /// @param responseRefArg the requester's acceptance's reference (a hit, the counter), or 0
    /// @param dealerRefArg the dealer's acceptance's reference (a counter), or 0
    /// @param refusalSideArg the side a refused acceptance names
    void hold(final int kindArg, final QuoteEntry quote, final long priceArg, final long quantityArg,
              final int sideArg, final long responseRefArg, final long dealerRefArg, final int refusalSideArg) {
        this.kind = kindArg;
        this.quoteId = quote.quoteId();
        this.dealer = quote.dealerSessionId();
        this.dealerAccount = quote.accountId();
        this.price = priceArg;
        this.quantity = quantityArg;
        this.side = sideArg;
        this.responseRef = responseRefArg;
        this.dealerRef = dealerRefArg;
        this.refusalSide = refusalSideArg;
        this.asked = false;
        this.deferred = false;
        this.checkId = 0L;
        this.deadlineMs = 0L;
    }

    /// The check is asked: its id and the deadline of its answer.
    ///
    /// @param checkIdArg the check's id
    /// @param deadline the answer's deadline, epoch ms
    void asked(final long checkIdArg, final long deadline) {
        this.checkId = checkIdArg;
        this.deadlineMs = deadline;
        this.asked = true;
        this.deferred = false;
    }

    /// The check ended: the trade is no longer held (the effects that waited stay, for the engine).
    void release() {
        this.kind = NONE;
        this.checkId = 0L;
        this.asked = false;
        this.deferred = false;
        this.deadlineMs = 0L;
    }

    /// Whether a trade is held, its check asked or not.
    ///
    /// @return `true` while pending
    boolean pending() {
        return kind != NONE;
    }

    /// Whether `participant`'s effect on its quote `quote` (0: its live quote) acts on the held quote.
    ///
    /// @param participant the dealer
    /// @param quote the quote named, or 0
    /// @return `true` when it must wait
    boolean actsOnHeld(final int participant, final long quote) {
        return kind != NONE && participant == dealer && (quote == 0L || quote == quoteId);
    }

    /// Keeps an effect until the check ends.
    ///
    /// @param effect the effect
    void await(final Waiting effect) {
        waiting.addLast(effect);
    }

    /// The next effect that waited, in log order, or `null`.
    ///
    /// @return the effect, or `null`
    @Nullable Waiting nextWaiting() {
        return waiting.pollFirst();
    }

    /// Drops the effects waiting (the RFQ ended at a start), passing each dealer's withdrawal on disconnect
    /// among them to `dealerDown` (Rule DC-3).
    ///
    /// @param dealerDown takes the dealer of each withdrawal dropped
    void dropWaiting(final IntConsumer dealerDown) {
        for (Waiting w = waiting.pollFirst(); w != null; w = waiting.pollFirst()) {
            if (w.kind() == WAIT_DEALER_DOWN) {
                dealerDown.accept(w.participant());
            }
        }
    }

    /// How many effects wait; for tests.
    ///
    /// @return the count
    int waitingCount() {
        return waiting.size();
    }

    /// AUTO_BEST: starts a search, unless one is under way.
    ///
    /// @return `true` when a new search started
    boolean startSearch() {
        if (searching) {
            return false;
        }
        searching = true;
        Arrays.fill(tried, 0L);
        return true;
    }

    /// AUTO_BEST: whether the quote in the dealer's slot was tried by this search.
    ///
    /// @param slot the dealer's slot
    /// @param quote the quote
    /// @return `true` once tried
    boolean triedQuote(final int slot, final long quote) {
        return slot >= 0 && slot < tried.length && tried[slot] == quote;
    }

    /// AUTO_BEST: marks the quote in the dealer's slot tried.
    ///
    /// @param slot the dealer's slot
    /// @param quote the quote
    void markTried(final int slot, final long quote) {
        if (slot >= tried.length) {
            tried = Arrays.copyOf(tried, slot + 1);
        }
        if (slot >= 0) {
            tried[slot] = quote;
        }
    }

    /// AUTO_BEST: the search ended.
    void endSearch() {
        searching = false;
    }

    /// AUTO_BEST: whether a search is under way.
    ///
    /// @return `true` while searching
    boolean searching() {
        return searching;
    }

    int kind() { return kind; }
    long checkId() { return checkId; }
    boolean asked() { return asked; }
    long deadlineMs() { return deadlineMs; }
    long quoteId() { return quoteId; }
    int dealer() { return dealer; }
    int dealerAccount() { return dealerAccount; }
    long price() { return price; }
    long quantity() { return quantity; }
    int side() { return side; }
    long responseRef() { return responseRef; }
    long dealerRef() { return dealerRef; }
    int refusalSide() { return refusalSide; }
    int requesterFirm() { return requesterFirm; }
    int requesterAccount() { return requesterAccount; }

    /// Whether the check waits for the day's cut's marker before it is asked.
    ///
    /// @return `true` when deferred
    boolean deferred() {
        return deferred;
    }

    /// Defers the check until the day's cut's marker.
    void defer() {
        this.deferred = true;
    }

    /// Whether the selection was under way when a day's cut was applied, which waits for it.
    ///
    /// @return `true` when the cut waits for it
    boolean beforeCut() {
        return beforeCut;
    }

    /// Sets whether the day's cut waits for this selection.
    ///
    /// @param value `true` when it does
    void beforeCut(final boolean value) {
        this.beforeCut = value;
    }

    /// Clears everything, with the processor.
    void reset() {
        release();
        waiting.clear();
        searching = false;
        beforeCut = false;
        quoteId = 0L;
        dealer = 0;
        dealerAccount = 0;
        price = 0L;
        quantity = 0L;
        side = 0;
        responseRef = 0L;
        dealerRef = 0L;
        refusalSide = 0;
        requesterFirm = 0;
        requesterAccount = 0;
    }

    /// ADR 065 (T-0310): the trade held, the check, the cut's hold, the search and the effects waiting (each by
    /// its kind, logged time, participant, quote, flag, text and command type); the tests' replay check
    /// compares it.
    @Override
    public String toString() {
        StringBuilder effects = new StringBuilder();
        for (final Waiting w : waiting) {
            RfqCommand command = w.command();
            effects.append(w.kind()).append('@').append(w.timeMs()).append(':').append(w.participant()).append('/')
                .append(w.quoteId()).append('/').append(w.flag()).append('/').append(w.text()).append('/')
                .append(command != null ? command.commandType() : -1).append(' ');
        }
        return "kind=" + kind + " check=" + checkId + '/' + asked + '/' + deferred + '/' + beforeCut + " deadline="
            + deadlineMs + " quote=" + quoteId + " dealer=" + dealer + '/' + dealerAccount + " trade=" + price + 'x'
            + quantity + '/' + side + " refs=" + responseRef + '/' + dealerRef + '/' + refusalSide + " requester="
            + requesterFirm + '/' + requesterAccount + " searching=" + searching + " waiting=" + effects;
    }
}
