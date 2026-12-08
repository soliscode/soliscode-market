/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;
import java.util.function.IntUnaryOperator;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.Quote;
import com.soliscode.market.api.RfqBestExecutionView;

/// T-0309 (RQ-9, Feature 011 design "Where it is captured: the engine"): one RFQ's best-execution
/// record as it is captured, pre-allocated per [RfqProcessor] and reused: the dealers invited, every
/// quote the engine accepted with its times and how it ended, the trade and the end. [#finish]
/// completes it in place (the ranks, the cover, the counts), and the log is then itself the record's
/// view, handed to the journal. Nothing here allocates while an RFQ runs, nor at [#finish]
/// (constitution N-10).
///
/// Quotes sit in slots; each slot carries its arrival number, and [#order] lists the slots in
/// arrival order, which the view's quote index follows. When every slot is taken, a new quote takes
/// the slot of the oldest quote no longer standing and [#quotesNotListed] counts the one dropped:
/// standing quotes are never dropped.
///
/// Thread safety: NOT thread-safe; the RFQ consumer thread only.
final class BestExecutionLog implements RfqBestExecutionView {

    /// The least number of quote slots by default (`market.rfq.best-execution.max-quotes`).
    static final int DEFAULT_MIN_QUOTES = 64;

    // --- the run's ---
    private String selectionStrategy = "";
    private long venueStartTimeMs;

    // --- the request ---
    private boolean opened;
    private long rfqId;
    private int instrumentId;
    private int side;
    /// T-0312: the side the requester took in the trade, a `TRADE_SIDE_` code; none without a trade.
    private int tradeSide;
    private long quantity;
    private int quoteType;
    private int requesterParticipantId;
    private int requesterFirmId;
    private int requesterAccountId;
    private int executionMode;
    private int presentation;
    private int firmsAsked;

    // --- times, the end, the trade ---
    private long openTimeMs;
    private long quotingClosedTimeMs;
    private long endTimeMs;
    private boolean endKnown;
    private int outcome = OUTCOME_EXPIRED;
    private String endText = "";
    private long tradeId;
    private long executedQuoteId;
    private long tradePrice;
    private long tradeQuantity;

    // --- completed by finish ---
    private long coverPrice;
    private long coverQuoteId;
    private int dealersAnswering;
    private int dealersQuoting;
    private int dealersPassing;
    private int quotesNotListed;

    // --- dealer slots, in invitation order ---
    private final int[] dealerSession;
    private final int[] dealerParticipant;
    private final int[] dealerFirm;
    private final boolean[] dealerQuoted;
    private final boolean[] dealerPassed;
    private final long[] dealerFirstResponse;
    private int dealerCount;

    // --- quote slots ---
    private int capacity;
    private long nextArrival;
    private long[] arrival;
    private long[] quoteId;
    private int[] quoteDealer;
    private int[] quoteParticipant;
    private int[] quoteFirm;
    private int[] quoteKind;
    private long[] bid;
    private long[] offer;
    private long[] bidSize;
    private long[] offerSize;
    private long[] validUntil;
    private long[] received;
    private long[] ended;
    private int[] end;
    private int[] bidRank;
    private int[] offerRank;
    private int[] strategyRank;
    /// The slots in use, in arrival order.
    private int[] order;
    private int used;
    /// Scratch for [#finish]: the standing slots, and a sort's.
    private int[] standing;
    private int[] sorted;

    /// Creates a log.
    ///
    /// @param maxQuotes quote slots
    /// @param maxDealers dealer slots: the most dealers an RFQ invites
    BestExecutionLog(final int maxQuotes, final int maxDealers) {
        this.dealerSession = new int[maxDealers];
        this.dealerParticipant = new int[maxDealers];
        this.dealerFirm = new int[maxDealers];
        this.dealerQuoted = new boolean[maxDealers];
        this.dealerPassed = new boolean[maxDealers];
        this.dealerFirstResponse = new long[maxDealers];
        allocate(maxQuotes);
    }

    /// The default number of quote slots for a dealer capacity: the larger of 64 and it.
    ///
    /// @param maxDealers the dealer capacity
    /// @return the slots
    static int defaultMaxQuotes(final int maxDealers) {
        return Math.max(DEFAULT_MIN_QUOTES, maxDealers);
    }

    /// Re-allocates the quote slots, at start-up only; clears the log.
    ///
    /// @param maxQuotes quote slots, at least 1
    void resize(final int maxQuotes) {
        if (maxQuotes != capacity) {
            allocate(maxQuotes);
        }
        reset();
    }

    private void allocate(final int maxQuotes) {
        int n = Math.max(1, maxQuotes);
        this.capacity = n;
        this.arrival = new long[n];
        this.quoteId = new long[n];
        this.quoteDealer = new int[n];
        this.quoteParticipant = new int[n];
        this.quoteFirm = new int[n];
        this.quoteKind = new int[n];
        this.bid = new long[n];
        this.offer = new long[n];
        this.bidSize = new long[n];
        this.offerSize = new long[n];
        this.validUntil = new long[n];
        this.received = new long[n];
        this.ended = new long[n];
        this.end = new int[n];
        this.bidRank = new int[n];
        this.offerRank = new int[n];
        this.strategyRank = new int[n];
        this.order = new int[n];
        this.standing = new int[n];
        this.sorted = new int[n];
        this.used = 0;
    }

    /// The number of quote slots.
    ///
    /// @return the capacity
    int capacity() {
        return capacity;
    }

    /// What names this run in every record: the quote-selection strategy and when the engine started.
    ///
    /// @param strategy the strategy's name, empty when not known
    /// @param venueStartMs when this run of the RFQ engine started
    void identify(final String strategy, final long venueStartMs) {
        this.selectionStrategy = strategy;
        this.venueStartTimeMs = venueStartMs;
    }

    /// The request was accepted: the log is open, and only an open log makes a record.
    ///
    /// @param rfqIdArg the RFQ
    /// @param instrumentIdArg the instrument
    /// @param sideArg the request's side
    /// @param quantityArg the quantity asked
    /// @param quoteTypeArg 1 firm only, 0 indicative allowed
    /// @param requesterParticipant the requester's participant id
    /// @param requesterFirm the requester's firm
    /// @param requesterAccount the requester's account
    /// @param mode the execution mode code
    /// @param presentationArg the presentation code
    /// @param firms the distinct firms invited
    /// @param timeMs the request's command time
    void open(final long rfqIdArg, final int instrumentIdArg, final int sideArg, final long quantityArg,
              final int quoteTypeArg, final int requesterParticipant, final int requesterFirm,
              final int requesterAccount, final int mode, final int presentationArg, final int firms,
              final long timeMs) {
        this.opened = true;
        this.rfqId = rfqIdArg;
        this.instrumentId = instrumentIdArg;
        this.side = sideArg;
        this.quantity = quantityArg;
        this.quoteType = quoteTypeArg;
        this.requesterParticipantId = requesterParticipant;
        this.requesterFirmId = requesterFirm;
        this.requesterAccountId = requesterAccount;
        this.executionMode = mode;
        this.presentation = presentationArg;
        this.firmsAsked = firms;
        this.openTimeMs = timeMs;
    }

    /// A dealer invited, in invitation order.
    ///
    /// @param dealer the id the engine knows the dealer by
    /// @param firm its firm, or 0
    void invite(final int dealer, final int firm) {
        if (dealerCount >= dealerSession.length) {
            return;
        }
        int d = dealerCount++;
        dealerSession[d] = dealer;
        dealerParticipant[d] = 0;
        dealerFirm[d] = firm;
        dealerQuoted[d] = false;
        dealerPassed[d] = false;
        dealerFirstResponse[d] = 0L;
    }

    /// Whether the request was accepted (a refused one makes no record).
    ///
    /// @return `true` once [#open] has run
    boolean opened() {
        return opened;
    }

    /// A quote the engine accepted: a slot of its own; the dealer's quote still standing, if any, ends
    /// [#END_REPLACED].
    ///
    /// @param dealer the id the engine knows the dealer by
    /// @param id the venue's quote id
    /// @param kind the QuoteType: 1 tradeable, 0 indicative
    /// @param bidPrice the bid, or 0
    /// @param offerPrice the offer, or 0
    /// @param bidQuantity the size the bid stands for: stated, else the requested size (T-0358)
    /// @param offerQuantity the size the offer stands for, likewise
    /// @param validUntilMs its ValidUntilTime, or 0
    /// @param timeMs the quote's command time
    void quoteAccepted(final int dealer, final long id, final int kind, final long bidPrice, final long offerPrice,
                       final long bidQuantity, final long offerQuantity, final long validUntilMs, final long timeMs) {
        int previous = standingOfDealer(dealer);
        if (previous >= 0) {
            end[previous] = END_REPLACED;
            ended[previous] = timeMs;
        }
        int d = dealerIndex(dealer);
        int firm = 0;
        if (d >= 0) {
            if (!dealerQuoted[d] && !dealerPassed[d]) {
                dealerFirstResponse[d] = timeMs;
            }
            dealerQuoted[d] = true;
            firm = dealerFirm[d];
        }
        int s = claimSlot();
        if (s < 0) {
            quotesNotListed++;
            return;
        }
        arrival[s] = ++nextArrival;
        quoteId[s] = id;
        quoteDealer[s] = dealer;
        quoteParticipant[s] = 0;
        quoteFirm[s] = firm;
        quoteKind[s] = kind;
        bid[s] = bidPrice;
        offer[s] = offerPrice;
        bidSize[s] = bidPrice > 0 ? bidQuantity : 0L;
        offerSize[s] = offerPrice > 0 ? offerQuantity : 0L;
        validUntil[s] = validUntilMs;
        received[s] = timeMs;
        ended[s] = 0L;
        end[s] = END_STANDING;
        bidRank[s] = 0;
        offerRank[s] = 0;
        strategyRank[s] = 0;
    }

    /// A standing quote stopped standing.
    ///
    /// @param id the venue's quote id
    /// @param how one of the `END_` codes
    /// @param timeMs when: the command's time, or an expired quote's ValidUntilTime
    void quoteEnded(final long id, final int how, final long timeMs) {
        int s = standingOf(id);
        if (s >= 0) {
            end[s] = how;
            ended[s] = timeMs;
        }
    }

    /// The dealer passed: its first response if it had none, and its standing quote ends
    /// [#END_PASSED].
    ///
    /// @param dealer the id the engine knows the dealer by
    /// @param timeMs the pass's command time
    void dealerPassed(final int dealer, final long timeMs) {
        int d = dealerIndex(dealer);
        if (d >= 0) {
            if (!dealerQuoted[d] && !dealerPassed[d]) {
                dealerFirstResponse[d] = timeMs;
            }
            dealerPassed[d] = true;
        }
        int s = standingOfDealer(dealer);
        if (s >= 0) {
            end[s] = END_PASSED;
            ended[s] = timeMs;
        }
    }

    /// Quoting closed (the first time only).
    ///
    /// @param timeMs the closing command's time
    void quotingClosed(final long timeMs) {
        if (quotingClosedTimeMs == 0L) {
            quotingClosedTimeMs = timeMs;
        }
    }

    /// The RFQ traded: the trade, its quote [#END_EXECUTED], the end, and the cover (Rule BX-3), worked
    /// out here from the quotes standing at the trade (T-0314: the engine tells the cover dealer from it,
    /// so the dealer told and the record agree). Allocates nothing.
    ///
    /// @param id the quote traded
    /// @param trade the trade's id
    /// @param price the trade's price
    /// @param qty the trade's quantity
    /// @param timeMs the trade's command time
    /// @param collector the RFQ's quotes, still intact
    /// @param tradeSideArg the side the requester took (T-0312), [RfqBestExecutionView#TRADE_SIDE_BUY] or
    ///     [RfqBestExecutionView#TRADE_SIDE_SELL]: the cover is on it
    void executed(final long id, final long trade, final long price, final long qty, final long timeMs,
                  final QuoteCollector collector, final int tradeSideArg) {
        quoteEnded(id, END_EXECUTED, timeMs);
        this.tradeSide = tradeSideArg;
        this.tradeId = trade;
        this.executedQuoteId = id;
        this.tradePrice = price;
        this.tradeQuantity = qty;
        this.outcome = OUTCOME_TRADED;
        this.endText = "";
        this.endTimeMs = timeMs;
        this.endKnown = true;
        cover(collector);
    }

    /// T-0314: the cover's quote id, from the trade on (0 when there is none, or no trade).
    ///
    /// @return the venue's id of the cover quote, or 0
    long coverAtTrade() {
        return coverQuoteId;
    }

    /// The RFQ ended with no trade, as the requester was told.
    ///
    /// @param how one of the `OUTCOME_` codes
    /// @param text the Text the requester was told
    /// @param timeMs the ending command's time
    void ended(final int how, final String text, final long timeMs) {
        if (outcome == OUTCOME_TRADED && endKnown) {
            return;
        }
        this.outcome = how;
        this.endText = text;
        this.endTimeMs = timeMs;
        this.endKnown = true;
    }

    /// Completes the record in place (Feature 011 design "Terms", "Ranks"): a live quote whose
    /// ValidUntilTime is at or before the end ends [#END_EXPIRED] at it; the standing quotes (the
    /// tradeable, live ones and the one executed) get their price ranks and strategy rank; the cover;
    /// the counts; each dealer's participant id. Allocates nothing.
    ///
    /// @param collector the RFQ's quotes, still intact
    /// @param selector the venue's quote selector, as AUTO_BEST ranks
    /// @param sideWire the request's side
    /// @param sizeCap the most of a quote's size that counts, as AUTO_BEST passes it
    /// @param participantOf a dealer's participant id, 0 when not known
    /// @param endArg the end, when no end was recorded
    void finish(final QuoteCollector collector, final QuoteSelector selector, final int sideWire,
                final long sizeCap, final IntUnaryOperator participantOf, final long endArg) {
        if (!endKnown) {
            endTimeMs = endArg;
            endKnown = true;
        }
        int standingCount = collectStanding(collector, participantOf);
        rankOffers(standingCount);
        rankBids(standingCount);
        // T-0312: an RFQ that traded ranks on the side traded (a two-way request's chosen side), else its own.
        int rankSide = tradeSide == TRADE_SIDE_BUY ? 0 : tradeSide == TRADE_SIDE_SELL ? 1 : sideWire;
        rankByStrategy(collector, selector, rankSide, sizeCap, standingCount);
        // T-0314: the cover was worked out at the trade ([#executed]) and is kept.
        countDealers(participantOf);
    }

    /// [#finish]'s first pass over the quotes: ranks cleared, participants set, a live quote past its
    /// ValidUntilTime ended [#END_EXPIRED]; the standing ones (tradeable and live, or executed) listed.
    ///
    /// @return how many quotes are standing
    private int collectStanding(final QuoteCollector collector, final IntUnaryOperator participantOf) {
        int standingCount = 0;
        for (int k = 0; k < used; k++) {
            int s = order[k];
            bidRank[s] = 0;
            offerRank[s] = 0;
            strategyRank[s] = 0;
            quoteParticipant[s] = participantOf.applyAsInt(quoteDealer[s]);
            if (end[s] == END_EXECUTED) {
                standing[standingCount++] = s;
                continue;
            }
            if (end[s] != END_STANDING) {
                continue;
            }
            QuoteEntry entry = liveEntry(collector, s);
            if (entry == null) {
                continue;
            }
            if (pastValidity(s)) {
                // Rule Q-S-6: its expiry can still be queued; it is not standing, whatever the collector says.
                end[s] = END_EXPIRED;
                ended[s] = validUntil[s];
                continue;
            }
            if (entry.isTradeable()) {
                standing[standingCount++] = s;
            }
        }
        return standingCount;
    }

    /// [#finish]'s dealer counts, and each dealer's participant id.
    private void countDealers(final IntUnaryOperator participantOf) {
        dealersQuoting = 0;
        dealersPassing = 0;
        dealersAnswering = 0;
        for (int d = 0; d < dealerCount; d++) {
            dealerParticipant[d] = participantOf.applyAsInt(dealerSession[d]);
            if (dealerQuoted[d]) {
                dealersQuoting++;
            }
            if (dealerPassed[d]) {
                dealersPassing++;
            }
            if (dealerQuoted[d] || dealerPassed[d]) {
                dealersAnswering++;
            }
        }
    }

    /// Offers ascending, ties by receipt then arrival.
    private void rankOffers(final int standingCount) {
        int n = 0;
        for (int i = 0; i < standingCount; i++) {
            int s = standing[i];
            if (offer[s] > 0L) {
                n = insert(s, n, true);
            }
        }
        for (int r = 0; r < n; r++) {
            offerRank[sorted[r]] = r + 1;
        }
    }

    /// Bids descending, ties by receipt then arrival.
    private void rankBids(final int standingCount) {
        int n = 0;
        for (int i = 0; i < standingCount; i++) {
            int s = standing[i];
            if (bid[s] > 0L) {
                n = insert(s, n, false);
            }
        }
        for (int r = 0; r < n; r++) {
            bidRank[sorted[r]] = r + 1;
        }
    }

    /// Insertion into [#sorted], of `n` slots so far; returns the new count.
    private int insert(final int s, final int n, final boolean offers) {
        int j = n - 1;
        while (j >= 0 && before(s, sorted[j], offers)) {
            sorted[j + 1] = sorted[j];
            j--;
        }
        sorted[j + 1] = s;
        return n + 1;
    }

    /// Whether slot `a` ranks before slot `b`.
    private boolean before(final int a, final int b, final boolean offers) {
        long pa = offers ? offer[a] : bid[a];
        long pb = offers ? offer[b] : bid[b];
        if (pa != pb) {
            return offers ? pa < pb : pa > pb;
        }
        if (received[a] != received[b]) {
            return received[a] < received[b];
        }
        return arrival[a] < arrival[b];
    }

    /// The order the selector puts the collector's tradeable quotes in, counting standing ones only.
    private void rankByStrategy(final QuoteCollector collector, final QuoteSelector selector, final int sideWire,
                                final long sizeCap, final int standingCount) {
        List<Quote> ranked = selector.selectAndRank(collector, sideWire, sizeCap);
        int rank = 0;
        int n = ranked.size();
        for (int i = 0; i < n; i++) {
            long id = ranked.get(i).quoteId();
            for (int k = 0; k < standingCount; k++) {
                int s = standing[k];
                if (quoteId[s] == id && strategyRank[s] == 0) {
                    strategyRank[s] = ++rank;
                    break;
                }
            }
        }
    }

    /// The cover (Rule BX-3): on the side the requester traded, the best price of a quote standing at
    /// the trade (firm, live, its ValidUntilTime not passed) other than the one executed, ties as the
    /// price ranks break them ([#before]: receipt, then arrival); none when no other quote stands.
    private void cover(final QuoteCollector collector) {
        coverPrice = 0L;
        coverQuoteId = 0L;
        // T-0312: on the side the requester took.
        boolean buy = tradeSide == TRADE_SIDE_BUY;
        int best = -1;
        for (int k = 0; k < used; k++) {
            int s = order[k];
            if (end[s] != END_STANDING || pastValidity(s)) {
                continue;
            }
            QuoteEntry entry = liveEntry(collector, s);
            if (entry == null || !entry.isTradeable() || (buy ? offer[s] : bid[s]) <= 0L) {
                continue;
            }
            if (best < 0 || before(s, best, buy)) {
                best = s;
            }
        }
        if (best >= 0) {
            coverPrice = buy ? offer[best] : bid[best];
            coverQuoteId = quoteId[best];
        }
    }

    /// The collector's entry for slot `s`, when it is still that dealer's live quote; else `null`.
    private @Nullable QuoteEntry liveEntry(final QuoteCollector collector, final int s) {
        QuoteEntry entry = collector.getByQuoteId(quoteId[s]);
        return entry != null && entry.isActive() && entry.dealerSessionId() == quoteDealer[s] ? entry : null;
    }

    /// Whether slot `s`'s ValidUntilTime is at or before the end (Rule Q-S-6).
    private boolean pastValidity(final int s) {
        return validUntil[s] != 0L && validUntil[s] <= endTimeMs;
    }

    /// Clears the log for the next RFQ; the run's strategy and start stay.
    void reset() {
        opened = false;
        rfqId = 0L;
        instrumentId = 0;
        side = 0;
        tradeSide = TRADE_SIDE_NONE;
        quantity = 0L;
        quoteType = 0;
        requesterParticipantId = 0;
        requesterFirmId = 0;
        requesterAccountId = 0;
        executionMode = 0;
        presentation = 0;
        firmsAsked = 0;
        openTimeMs = 0L;
        quotingClosedTimeMs = 0L;
        endTimeMs = 0L;
        endKnown = false;
        outcome = OUTCOME_EXPIRED;
        endText = "";
        tradeId = 0L;
        executedQuoteId = 0L;
        tradePrice = 0L;
        tradeQuantity = 0L;
        coverPrice = 0L;
        coverQuoteId = 0L;
        dealersAnswering = 0;
        dealersQuoting = 0;
        dealersPassing = 0;
        quotesNotListed = 0;
        dealerCount = 0;
        used = 0;
        nextArrival = 0L;
    }

    // --- slots ---

    /// A free slot, or the oldest one no longer standing (dropped and counted); -1 when every slot
    /// stands.
    private int claimSlot() {
        if (used < capacity) {
            int s = used;
            order[used++] = s;
            return s;
        }
        for (int k = 0; k < used; k++) {
            int s = order[k];
            if (end[s] != END_STANDING && end[s] != END_EXECUTED) {
                System.arraycopy(order, k + 1, order, k, used - k - 1);
                order[used - 1] = s;
                quotesNotListed++;
                return s;
            }
        }
        return -1;
    }

    private int standingOf(final long id) {
        for (int k = 0; k < used; k++) {
            int s = order[k];
            if (quoteId[s] == id && end[s] == END_STANDING) {
                return s;
            }
        }
        return -1;
    }

    private int standingOfDealer(final int dealer) {
        for (int k = 0; k < used; k++) {
            int s = order[k];
            if (quoteDealer[s] == dealer && end[s] == END_STANDING) {
                return s;
            }
        }
        return -1;
    }

    private int dealerIndex(final int dealer) {
        for (int d = 0; d < dealerCount; d++) {
            if (dealerSession[d] == dealer) {
                return d;
            }
        }
        return -1;
    }

    // --- ADR 066 (T-0614, section 4): the snapshot ---

    /// Writes the record as captured so far: the run's identity, the request, the times and the end, the
    /// dealer slots in invitation order, and the quote slots in use with their arrival order.
    ///
    /// @param out the snapshot
    void write(final SnapshotOut out) {
        out.putInt(capacity);
        out.putString(selectionStrategy);
        out.putLong(venueStartTimeMs);
        out.putBoolean(opened);
        out.putLong(rfqId);
        out.putInt(instrumentId);
        out.putInt(side);
        out.putInt(tradeSide);
        out.putLong(quantity);
        out.putInt(quoteType);
        out.putInt(requesterParticipantId);
        out.putInt(requesterFirmId);
        out.putInt(requesterAccountId);
        out.putInt(executionMode);
        out.putInt(presentation);
        out.putInt(firmsAsked);
        out.putLong(openTimeMs);
        out.putLong(quotingClosedTimeMs);
        out.putLong(endTimeMs);
        out.putBoolean(endKnown);
        out.putInt(outcome);
        out.putString(endText);
        out.putLong(tradeId);
        out.putLong(executedQuoteId);
        out.putLong(tradePrice);
        out.putLong(tradeQuantity);
        out.putLong(coverPrice);
        out.putLong(coverQuoteId);
        out.putInt(dealersAnswering);
        out.putInt(dealersQuoting);
        out.putInt(dealersPassing);
        out.putInt(quotesNotListed);
        out.putInt(dealerCount);
        for (int d = 0; d < dealerCount; d++) {
            out.putInt(dealerSession[d]);
            out.putInt(dealerParticipant[d]);
            out.putInt(dealerFirm[d]);
            out.putBoolean(dealerQuoted[d]);
            out.putBoolean(dealerPassed[d]);
            out.putLong(dealerFirstResponse[d]);
        }
        out.putLong(nextArrival);
        out.putInt(used);
        for (int k = 0; k < used; k++) {
            out.putInt(order[k]);
        }
        for (int s = 0; s < used; s++) {
            writeSlot(out, s);
        }
    }

    private void writeSlot(final SnapshotOut out, final int s) {
        out.putLong(arrival[s]);
        out.putLong(quoteId[s]);
        out.putInt(quoteDealer[s]);
        out.putInt(quoteParticipant[s]);
        out.putInt(quoteFirm[s]);
        out.putInt(quoteKind[s]);
        out.putLong(bid[s]);
        out.putLong(offer[s]);
        out.putLong(bidSize[s]);
        out.putLong(offerSize[s]);
        out.putLong(validUntil[s]);
        out.putLong(received[s]);
        out.putLong(ended[s]);
        out.putInt(end[s]);
        out.putInt(bidRank[s]);
        out.putInt(offerRank[s]);
        out.putInt(strategyRank[s]);
    }

    /// Reads what [#write] wrote, the quote slots re-allocated to the written capacity.
    ///
    /// @param in the snapshot
    void read(final SnapshotIn in) {
        resize(in.getInt());
        selectionStrategy = in.getString();
        venueStartTimeMs = in.getLong();
        opened = in.getBoolean();
        rfqId = in.getLong();
        instrumentId = in.getInt();
        side = in.getInt();
        tradeSide = in.getInt();
        quantity = in.getLong();
        quoteType = in.getInt();
        requesterParticipantId = in.getInt();
        requesterFirmId = in.getInt();
        requesterAccountId = in.getInt();
        executionMode = in.getInt();
        presentation = in.getInt();
        firmsAsked = in.getInt();
        openTimeMs = in.getLong();
        quotingClosedTimeMs = in.getLong();
        endTimeMs = in.getLong();
        endKnown = in.getBoolean();
        outcome = in.getInt();
        endText = in.getString();
        tradeId = in.getLong();
        executedQuoteId = in.getLong();
        tradePrice = in.getLong();
        tradeQuantity = in.getLong();
        coverPrice = in.getLong();
        coverQuoteId = in.getLong();
        dealersAnswering = in.getInt();
        dealersQuoting = in.getInt();
        dealersPassing = in.getInt();
        quotesNotListed = in.getInt();
        readDealers(in);
        nextArrival = in.getLong();
        used = in.getInt();
        for (int k = 0; k < used; k++) {
            order[k] = in.getInt();
        }
        for (int s = 0; s < used; s++) {
            readSlot(in, s);
        }
    }

    private void readDealers(final SnapshotIn in) {
        dealerCount = in.getInt();
        if (dealerCount > dealerSession.length) {
            throw new IllegalStateException("RFQ snapshot: " + dealerCount + " dealers in a best-execution record, "
                + "the processor has " + dealerSession.length);
        }
        for (int d = 0; d < dealerCount; d++) {
            dealerSession[d] = in.getInt();
            dealerParticipant[d] = in.getInt();
            dealerFirm[d] = in.getInt();
            dealerQuoted[d] = in.getBoolean();
            dealerPassed[d] = in.getBoolean();
            dealerFirstResponse[d] = in.getLong();
        }
    }

    private void readSlot(final SnapshotIn in, final int s) {
        arrival[s] = in.getLong();
        quoteId[s] = in.getLong();
        quoteDealer[s] = in.getInt();
        quoteParticipant[s] = in.getInt();
        quoteFirm[s] = in.getInt();
        quoteKind[s] = in.getInt();
        bid[s] = in.getLong();
        offer[s] = in.getLong();
        bidSize[s] = in.getLong();
        offerSize[s] = in.getLong();
        validUntil[s] = in.getLong();
        received[s] = in.getLong();
        ended[s] = in.getLong();
        end[s] = in.getInt();
        bidRank[s] = in.getInt();
        offerRank[s] = in.getInt();
        strategyRank[s] = in.getInt();
    }

    // --- the view ---

    @Override public long venueStartTimeMs() { return venueStartTimeMs; }
    @Override public long rfqId() { return rfqId; }
    @Override public int instrumentId() { return instrumentId; }
    @Override public int side() { return side; }
    @Override public int tradeSide() { return tradeSide; }
    @Override public long quantity() { return quantity; }
    @Override public int quoteType() { return quoteType; }
    @Override public int requesterParticipantId() { return requesterParticipantId; }
    @Override public int requesterFirmId() { return requesterFirmId; }
    @Override public int requesterAccountId() { return requesterAccountId; }
    @Override public int executionMode() { return executionMode; }
    @Override public int presentation() { return presentation; }
    @Override public String selectionStrategy() { return selectionStrategy; }
    @Override public long openTimeMs() { return openTimeMs; }
    @Override public long quotingClosedTimeMs() { return quotingClosedTimeMs; }
    @Override public long endTimeMs() { return endTimeMs; }
    @Override public long timeInCompetitionMs() { return openTimeMs > 0L ? endTimeMs - openTimeMs : 0L; }
    @Override public int outcome() { return outcome; }
    @Override public String endText() { return endText; }
    @Override public long tradeId() { return tradeId; }
    @Override public long executedQuoteId() { return executedQuoteId; }
    @Override public long tradePrice() { return tradePrice; }
    @Override public long tradeQuantity() { return tradeQuantity; }
    @Override public long coverPrice() { return coverPrice; }
    @Override public long coverQuoteId() { return coverQuoteId; }
    @Override public int dealersAsked() { return dealerCount; }
    @Override public int firmsAsked() { return firmsAsked; }
    @Override public int dealersAnswering() { return dealersAnswering; }
    @Override public int dealersQuoting() { return dealersQuoting; }
    @Override public int dealersPassing() { return dealersPassing; }
    @Override public int quotesNotListed() { return quotesNotListed; }
    @Override public boolean incomplete() { return false; }
    @Override public int dealerCount() { return dealerCount; }
    @Override public int dealerParticipantId(final int i) { return dealerParticipant[i]; }
    @Override public int dealerFirmId(final int i) { return dealerFirm[i]; }
    @Override public boolean dealerQuoted(final int i) { return dealerQuoted[i]; }
    @Override public boolean dealerPassed(final int i) { return dealerPassed[i]; }
    @Override public long dealerFirstResponseTimeMs(final int i) { return dealerFirstResponse[i]; }
    @Override public int quoteCount() { return used; }
    @Override public long quoteId(final int i) { return quoteId[order[i]]; }
    @Override public int quoteDealerParticipantId(final int i) { return quoteParticipant[order[i]]; }
    @Override public int quoteDealerFirmId(final int i) { return quoteFirm[order[i]]; }
    @Override public int quoteTypeOf(final int i) { return quoteKind[order[i]]; }
    @Override public long bidPrice(final int i) { return bid[order[i]]; }
    @Override public long offerPrice(final int i) { return offer[order[i]]; }
    @Override public long bidSize(final int i) { return bidSize[order[i]]; }
    @Override public long offerSize(final int i) { return offerSize[order[i]]; }
    @Override public long validUntilTimeMs(final int i) { return validUntil[order[i]]; }
    @Override public long receivedTimeMs(final int i) { return received[order[i]]; }
    @Override public long endedTimeMs(final int i) { return ended[order[i]]; }
    @Override public int quoteEnd(final int i) { return end[order[i]]; }
    @Override public int bidRank(final int i) { return bidRank[order[i]]; }
    @Override public int offerRank(final int i) { return offerRank[order[i]]; }
    @Override public int strategyRank(final int i) { return strategyRank[order[i]]; }

    /// A quote's arrival number (1 for the RFQ's first quote), by which the view orders the quotes.
    ///
    /// @param i the quote's index
    /// @return the number
    long arrivalOf(final int i) {
        return arrival[order[i]];
    }
}
