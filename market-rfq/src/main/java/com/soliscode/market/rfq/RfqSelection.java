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
    /// ADR 066 (T-0614, section 5): the legs whose risk answer passed ([RfqCommand#RISK_LEG_REQUESTER],
    /// [RfqCommand#RISK_LEG_DEALER] bits), the legs answered, and a dealer's refusal kept until the requester's
    /// leg has passed (the requester's leg decides first).
    private int legsPassed;
    private int legsAnswered;
    private int dealerVerdict;
    private String dealerText = "";
    private int dealerScopeKind;
    private int dealerScopeId;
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

    /// ADR 066: the legs already answered.
    ///
    /// @return the `RISK_LEG` bits
    int legsAnswered() {
        return legsAnswered;
    }

    /// ADR 066: the legs whose answer passed.
    ///
    /// @return the `RISK_LEG` bits
    int legsPassed() {
        return legsPassed;
    }

    /// ADR 066: legs answered, and those of them that passed.
    ///
    /// @param answered the legs answered now
    /// @param passed those of them that passed
    void answered(final int answered, final int passed) {
        this.legsAnswered |= answered;
        this.legsPassed |= passed;
    }

    /// ADR 066: the dealer's leg refused, kept until the requester's leg is answered.
    ///
    /// @param verdict the dealer's verdict
    /// @param text its text
    /// @param scopeKind the blocked scope's kind
    /// @param scopeId the blocked scope's id
    void dealerRefused(final int verdict, final String text, final int scopeKind, final int scopeId) {
        this.dealerVerdict = verdict;
        this.dealerText = text;
        this.dealerScopeKind = scopeKind;
        this.dealerScopeId = scopeId;
    }

    int dealerVerdict() { return dealerVerdict; }
    String dealerText() { return dealerText; }
    int dealerScopeKind() { return dealerScopeKind; }
    int dealerScopeId() { return dealerScopeId; }

    /// The check ended: the trade is no longer held (the effects that waited stay, for the engine).
    void release() {
        this.legsPassed = 0;
        this.legsAnswered = 0;
        this.dealerVerdict = 0;
        this.dealerText = "";
        this.dealerScopeKind = 0;
        this.dealerScopeId = 0;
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
        RfqCommand command = effect.command();
        waiting.addLast(command == null || command instanceof RfqCommandCopy ? effect
            : new Waiting(effect.kind(), effect.timeMs(), RfqCommandCopy.of(command), effect.participant(),
                effect.quoteId(), effect.flag(), effect.text()));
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
            + requesterFirm + '/' + requesterAccount + " searching=" + searching + " legs=" + legsAnswered + '/'
            + legsPassed + " dealerRefusal=" + dealerVerdict + '/' + dealerText + '/' + dealerScopeKind + '/'
            + dealerScopeId + " tried=" + Arrays.toString(Arrays.copyOf(tried, triedLength())) + " waiting="
            + effects;
    }

    /// The tried slots up to the last one set.
    private int triedLength() {
        int n = tried.length;
        while (n > 0 && tried[n - 1] == 0L) {
            n--;
        }
        return n;
    }

    /// ADR 066 (T-0614, section 4): writes the selection for the engine's snapshot.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(kind);
        out.putLong(checkId);
        out.putBoolean(asked);
        out.putBoolean(deferred);
        out.putBoolean(beforeCut);
        out.putLong(deadlineMs);
        out.putLong(quoteId);
        out.putInt(dealer);
        out.putInt(dealerAccount);
        out.putLong(price);
        out.putLong(quantity);
        out.putInt(side);
        out.putLong(responseRef);
        out.putLong(dealerRef);
        out.putInt(refusalSide);
        out.putInt(requesterFirm);
        out.putInt(requesterAccount);
        out.putInt(legsPassed);
        out.putInt(legsAnswered);
        out.putInt(dealerVerdict);
        out.putString(dealerText);
        out.putInt(dealerScopeKind);
        out.putInt(dealerScopeId);
        out.putBoolean(searching);
        int n = triedLength();
        out.putInt(n);
        for (int i = 0; i < n; i++) {
            out.putLong(tried[i]);
        }
        out.putInt(waiting.size());
        for (final Waiting w : waiting) {
            out.putInt(w.kind());
            out.putLong(w.timeMs());
            out.putInt(w.participant());
            out.putLong(w.quoteId());
            out.putBoolean(w.flag());
            out.putString(w.text());
            RfqCommand command = w.command();
            out.putBoolean(command != null);
            if (command != null) {
                RfqCommandCopy.of(command).write(out);
            }
        }
    }

    /// ADR 066: reads what [#write] wrote, into a cleared selection.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        reset();
        kind = in.getInt();
        checkId = in.getLong();
        asked = in.getBoolean();
        deferred = in.getBoolean();
        beforeCut = in.getBoolean();
        deadlineMs = in.getLong();
        quoteId = in.getLong();
        dealer = in.getInt();
        dealerAccount = in.getInt();
        price = in.getLong();
        quantity = in.getLong();
        side = in.getInt();
        responseRef = in.getLong();
        dealerRef = in.getLong();
        refusalSide = in.getInt();
        requesterFirm = in.getInt();
        requesterAccount = in.getInt();
        legsPassed = in.getInt();
        legsAnswered = in.getInt();
        dealerVerdict = in.getInt();
        dealerText = in.getString();
        dealerScopeKind = in.getInt();
        dealerScopeId = in.getInt();
        searching = in.getBoolean();
        Arrays.fill(tried, 0L);
        int n = in.getInt();
        for (int i = 0; i < n; i++) {
            markTried(i, in.getLong());
        }
        int effects = in.getInt();
        for (int i = 0; i < effects; i++) {
            int effectKind = in.getInt();
            long timeMs = in.getLong();
            int participant = in.getInt();
            long quote = in.getLong();
            boolean flag = in.getBoolean();
            String text = in.getString();
            RfqCommand command = in.getBoolean() ? RfqCommandCopy.read(in) : null;
            waiting.addLast(new Waiting(effectKind, timeMs, command, participant, quote, flag, text));
        }
    }
}
