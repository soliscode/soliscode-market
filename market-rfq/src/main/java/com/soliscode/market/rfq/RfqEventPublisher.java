/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.PriceBasis;
import com.soliscode.market.api.RfqBestExecutionView;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqEventJournal;
import com.soliscode.market.api.RfqEventReader;

/// Publishes `RfqEvent` messages to the RFQ event journal, read by the session layer's RFQ response
/// poller, which sends the FIX message each stands for (T-0302, api-contracts "RFQ over FIX 4.4").
/// Every FIX code the events carry is a FIX 4.4 value (ADR 047).
///
/// ADR 048 (T-0306): the journal never drops an event; each names its target's participant
/// ([RfqEvent#participantId]), and a fill carries its trade's id, numbered from the RFQ command
/// that made it ([#beginCommand], [#nextTradeId]).
///
/// In Topology B/C, checks `isHeld()` before each write to prevent
/// stale primary from producing events.
///
/// Thread safety: called from the RFQ consumer thread only (producer side).
public class RfqEventPublisher {

    /// FIX QuoteStatus (297) values the engine reports.
    static final int QS_ACCEPTED = 0;
    static final int QS_CANCELED_FOR_SYMBOL = 1;
    static final int QS_CANCELED_ALL = 4;
    static final int QS_REJECTED = 5;
    static final int QS_REMOVED_FROM_MARKET = 6;
    static final int QS_EXPIRED = 7;
    static final int QS_QUOTE_NOT_FOUND = 9;
    /// T-0363: an invitation the dealer passed on.
    static final int QS_PASS = 11;
    /// FIX QuoteRespType (694) values sent to dealers.
    static final int RESP_COUNTER = 2;
    static final int RESP_EXPIRED = 3;
    static final int RESP_COVER = 4;
    static final int RESP_DONE_AWAY = 5;
    static final int RESP_PASS = 6;
    /// FIX QuoteRequestRejectReason (658) values.
    static final int REJECT_EXCHANGE_CLOSED = 2;
    static final int REJECT_EXCEEDS_LIMIT = 3;
    /// T-0311: Not Authorized to Request Quote, for a named dealer the requester may not ask.
    static final int REJECT_NOT_AUTHORIZED = 6;
    static final int REJECT_NO_MARKET = 8;
    static final int REJECT_OTHER = 99;

    /// ADR 048: the shard number of RFQ's trade ids in the fill-id form (`FillIdAllocator`), whose
    /// shards 0 to 14 are matching's.
    static final long TRADE_ID_SHARD = 15L;
    private static final int TRADE_ID_SHARD_SHIFT = 59;
    private static final int TRADE_ID_COUNT_BITS = 20;
    private static final long TRADE_ID_SEQ_MASK = (1L << (TRADE_ID_SHARD_SHIFT - TRADE_ID_COUNT_BITS)) - 1;

    private final RfqEventJournal journal;
    private final LeaseManager leaseManager;
    /// T-0305: whether a target is a dealer the engine knows is away.
    private IntPredicate awayDealer = target -> false;
    /// ADR 048: a target's participant id (0 when not known), stamped on every event.
    private IntUnaryOperator participantOf = target -> 0;
    /// ADR 065 (T-0310): the session an event's target is live on, by the participant the engine names; the
    /// identity unless the engine sets it (a processor driven alone names its targets by session).
    private IntUnaryOperator targetOf = participant -> participant;
    /// ADR 065 (section 5): while a start replays the command log, the journal's events in order, each
    /// compared with the one the replay makes instead of appending; `null` otherwise.
    private @Nullable RfqEventReader replayJournal;
    private RfqEventComparator comparator = RfqEventComparator.FIELDS;
    /// ADR 065: how many events the replay compared, and how many it wrote past the journal's end.
    private long replayCompared;
    private long replayWritten;
    /// ADR 065: the replay ran past the journal's end; what it makes from then on is appended.
    private boolean replayPastEnd;
    /// ADR 048: the number of the RFQ command being applied, and the trades it has made.
    private long commandSeqNo;
    private long tradesInCommand;
    /// T-0307: the venue time logged with the command being applied.
    private long commandTimeMs;
    /// T-0309: the one [RfqEvent#BEST_EXECUTION] event, reused for every record ([#publishBestExecution]).
    private final BestExecutionEvent bestExecutionEvent = new BestExecutionEvent();

    /// Creates a publisher writing to the RFQ event journal.
    ///
    /// @param journalArg the RFQ event journal
    /// @param leaseManagerArg lease manager for primary/standby gating
    public RfqEventPublisher(
            final RfqEventJournal journalArg,
            final LeaseManager leaseManagerArg) {
        this.journal = journalArg;
        this.leaseManager = leaseManagerArg;
    }

    /// The journal written to; for tests.
    ///
    /// @return the journal
    RfqEventJournal journal() {
        return journal;
    }

    /// ADR 048: the RFQ command with this number is being applied; the trades it makes are numbered
    /// under it.
    ///
    /// @param seqNo the command's number in the RFQ command log
    public void beginCommand(final long seqNo) {
        beginCommand(seqNo, 0L);
    }

    /// ADR 048, T-0307: the RFQ command with this number, logged at this venue time, is being applied;
    /// its fills carry the time (ADR 049).
    ///
    /// @param seqNo the command's number in the RFQ command log
    /// @param timeMs the venue time logged with it, epoch milliseconds
    public void beginCommand(final long seqNo, final long timeMs) {
        this.commandSeqNo = seqNo;
        this.tradesInCommand = 0;
        this.commandTimeMs = timeMs;
    }

    /// T-0307: the venue time logged with the command being applied.
    ///
    /// @return epoch milliseconds, 0 before any command
    public long commandTimeMs() {
        return commandTimeMs;
    }

    /// ADR 065 (T-0310, section 6): applies an effect that waited for a risk answer at its own logged time;
    /// the command's number and its trades are not changed.
    ///
    /// @param timeMs the effect's logged time, epoch milliseconds
    void applyAt(final long timeMs) {
        this.commandTimeMs = timeMs;
    }

    /// T-0308: whether events are published (the engine holds the lease); a standby's are suppressed.
    ///
    /// @return `true` when events are published
    public boolean publishing() {
        return leaseManager.isHeld();
    }

    /// ADR 048: the id of the next trade the current command makes, the same on both its legs:
    /// `(15 << 59) | (seqNo << 20) | n`, the fill-id form with RFQ's shard.
    ///
    /// @return the trade id
    public long nextTradeId() {
        long n = ++tradesInCommand;
        return (TRADE_ID_SHARD << TRADE_ID_SHARD_SHIFT) | ((commandSeqNo & TRADE_ID_SEQ_MASK) << TRADE_ID_COUNT_BITS)
                | n;
    }

    /// T-0307: the number of the command that executed the trade with this id ([#nextTradeId]).
    ///
    /// @param tradeId the trade id
    /// @return the command's number
    static long executedBy(final long tradeId) {
        return (tradeId >>> TRADE_ID_COUNT_BITS) & TRADE_ID_SEQ_MASK;
    }

    /// ADR 048: how to find a target's participant id, stamped on each event that names none.
    ///
    /// @param participantOfArg a target's participant id, or 0
    public void setParticipantOf(final IntUnaryOperator participantOfArg) {
        this.participantOf = participantOfArg;
    }

    /// ADR 065 (T-0310): how to find the live session of a participant the engine names as an event's
    /// target; 0 when it has none (the event is routed by its participant).
    ///
    /// @param targetOfArg a participant's live session, or 0
    public void setTargetOf(final IntUnaryOperator targetOfArg) {
        this.targetOf = targetOfArg;
    }

    /// ADR 065: the live session an event to `participant` goes to; 0 when it has none.
    ///
    /// @param participant the participant, as the engine names it
    /// @return the session, or 0
    public int targetOf(final int participant) {
        return targetOf.applyAsInt(participant);
    }

    /// ADR 065 (section 5): from now until [#endReplay], every event the engine makes is compared with the
    /// journal's next one (`journalArg` reads it from its start) instead of being appended; once the journal
    /// has no more, the events made are appended (the last run stopped before journaling them).
    ///
    /// @param journalArg a reader from the journal's start
    /// @param comparatorArg how two events are compared
    public void beginReplay(final RfqEventReader journalArg, final RfqEventComparator comparatorArg) {
        this.replayJournal = journalArg;
        this.comparator = comparatorArg;
        this.replayCompared = 0L;
        this.replayWritten = 0L;
        this.replayPastEnd = false;
    }

    /// ADR 065: ends the replay begun by [#beginReplay].
    ///
    /// @throws RfqReplayMismatchException when the journal holds events past the replay's end (the log lost
    ///     commands whose events were journaled)
    public void endReplay() {
        RfqEventReader journal0 = replayJournal;
        replayJournal = null;
        if (journal0 != null && !replayPastEnd && journal0.poll() != null) {
            throw new RfqReplayMismatchException("The RFQ event journal holds events past the replay of the "
                + "command log, from position " + journal0.position() + " (after command " + commandSeqNo
                + "): the command log lost commands whose events were journaled");
        }
    }

    /// ADR 065: whether a replay is under way ([#beginReplay]).
    ///
    /// @return `true` while replaying
    public boolean replaying() {
        return replayJournal != null;
    }

    /// ADR 065: the events the last replay compared with the journal's.
    ///
    /// @return the count
    public long replayCompared() {
        return replayCompared;
    }

    /// ADR 065: the events the last replay wrote past the journal's end.
    ///
    /// @return the count
    public long replayWritten() {
        return replayWritten;
    }

    /// ADR 065 (T-0310): the first time the engine numbers a CompID, journal-only ([RfqEvent#PARTICIPANT]).
    ///
    /// @param participant the RFQ participant number
    /// @param compId the CompID
    public void publishParticipant(final int participant, final String compId) {
        if (!leaseManager.isHeld() && replayJournal == null) {
            return; // standby -- suppress output
        }
        emit(new RecordEvent(RfqEvent.PARTICIPANT, participant, compId, 0L, 0L, 0, 0L));
    }

    /// ADR 065: the client's id behind a command, journal-only ([RfqEvent#RFQ_CONTEXT]), before the first
    /// event that echoes it.
    ///
    /// @param participant the sender's participant number
    /// @param clientIdKind which id the client sent, a `CLIENT_ID_` code
    /// @param clientId the client's id
    /// @param venueId the venue id the command was given, or 0
    /// @param rfqId the RFQ, when known, or 0
    public void publishContext(final int participant, final int clientIdKind, final String clientId,
                               final long venueId, final long rfqId) {
        if (!leaseManager.isHeld() && replayJournal == null) {
            return; // standby -- suppress output
        }
        emit(new RecordEvent(RfqEvent.RFQ_CONTEXT, participant, clientId, commandSeqNo, venueId, clientIdKind,
            rfqId));
    }

    /// T-0313: a target's participant id, as the engine knows it: for a dealer, the one kept for its
    /// dealer id, which outlives its disconnect; 0 when not known.
    ///
    /// @param target a session or dealer id
    /// @return its participant id, or 0
    public int participantOf(final int target) {
        return participantOf.applyAsInt(target);
    }

    /// The requester's QuoteRequest is taken: QuoteStatusReport, QuoteStatus 0, with when quoting
    /// closes. T-0309: it carries the command's time (`transactTimeMs`), the RFQ's open time, so that a
    /// restart's partial best-execution record has it.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock)
    public void publishRequestAccepted(final int requester, final long rfqId, final int instrumentId,
            final long expireTimeMs) {
        publish(new Event(RfqEvent.REQUEST_ACCEPTED, requester, QS_ACCEPTED, rfqId, 0, instrumentId, 0, 0, 0,
                0, 0, 0, expireTimeMs, -1, "", 0L, 0, 0L, 0, commandTimeMs));
    }

    /// The requester's QuoteRequest is refused: QuoteRequestReject.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ the request would have opened
    /// @param instrumentId the instrument, or 0
    /// @param reason the QuoteRequestRejectReason (658)
    /// @param text the reason in words
    public void publishRequestRejected(final int requester, final long rfqId, final int instrumentId,
            final int reason, final String text) {
        publish(new Event(RfqEvent.REQUEST_REJECTED, requester, reason, rfqId, 0, instrumentId, 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L, 0, 0L, 0, 0L));
    }

    /// T-0355 (RQ-21): the refusal of one line of a list refused as a whole, the event at `groupIndex`
    /// of a group of `groupSize`: the session layer sends the group as one QuoteRequestReject.
    ///
    /// @param requester the requester's session
    /// @param rfqId the line's RFQ id
    /// @param instrumentId the line's instrument
    /// @param reason the QuoteRequestRejectReason (658)
    /// @param text the reason in words
    /// @param groupIndex the event's place in the group, from 0
    /// @param groupSize the group's size
    public void publishRequestRejected(final int requester, final long rfqId, final int instrumentId,
            final int reason, final String text, final int groupIndex, final int groupSize) {
        publish(new Event(RfqEvent.REQUEST_REJECTED, requester, reason, rfqId, 0, instrumentId, 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L, 0, 0L, 0, 0L, groupIndex, groupSize));
    }

    /// T-0355 (RQ-21): an invitation to one line of a list whose dealers are invited with one
    /// QuoteRequest, the event at `groupIndex` of the dealer's group of `groupSize`.
    ///
    /// @param dealer the dealer
    /// @param rfqId the line's RFQ id
    /// @param instrumentId the instrument
    /// @param side the requester's side
    /// @param quantity the requested quantity
    /// @param expireTimeMs when quoting closes
    /// @param quoteType what the requester asked for
    /// @param groupIndex the event's place in the group, from 0
    /// @param groupSize the group's size
    public void publishInvitation(final int dealer, final long rfqId, final int instrumentId, final int side,
            final long quantity, final long expireTimeMs, final int quoteType, final int groupIndex,
            final int groupSize) {
        publishInvitation(dealer, rfqId, instrumentId, side, quantity, expireTimeMs, quoteType, groupIndex,
                groupSize, 0);
    }

    /// T-0313: as [#publishInvitation(int, long, int, int, long, long, int, int, int)], naming the
    /// requester when the RFQ's disclosure model names it while quoting.
    ///
    /// @param dealer the dealer
    /// @param rfqId the line's RFQ id
    /// @param instrumentId the instrument
    /// @param side the requester's side
    /// @param quantity the requested quantity
    /// @param expireTimeMs when quoting closes
    /// @param quoteType what the requester asked for
    /// @param groupIndex the event's place in the group, from 0; 0 when not grouped
    /// @param groupSize the group's size; 0 when not grouped
    /// @param counterparty the requester's participant id, or 0 to name no one
    public void publishInvitation(final int dealer, final long rfqId, final int instrumentId, final int side,
            final long quantity, final long expireTimeMs, final int quoteType, final int groupIndex,
            final int groupSize, final int counterparty) {
        publishInvitation(dealer, rfqId, instrumentId, side, quantity, expireTimeMs, quoteType, groupIndex,
                groupSize, counterparty, false);
    }

    /// T-0312 (RQ-12): as [#publishInvitation(int, long, int, int, long, long, int, int, int, int)], saying
    /// whether the RFQ hides the size ([RfqEvent#INVITATION_SIZE_HIDDEN]); the quantity is the true one either way.
    ///
    /// @param dealer the dealer
    /// @param rfqId the line's RFQ id
    /// @param instrumentId the instrument
    /// @param side the requester's side
    /// @param quantity the requested quantity
    /// @param expireTimeMs when quoting closes
    /// @param quoteType what the requester asked for
    /// @param groupIndex the event's place in the group, from 0; 0 when not grouped
    /// @param groupSize the group's size; 0 when not grouped
    /// @param counterparty the requester's participant id, or 0 to name no one
    /// @param sizeHidden whether the invitation leaves the size out
    public void publishInvitation(final int dealer, final long rfqId, final int instrumentId, final int side,
            final long quantity, final long expireTimeMs, final int quoteType, final int groupIndex,
            final int groupSize, final int counterparty, final boolean sizeHidden) {
        publish(new Event(RfqEvent.INVITATION, dealer, sizeHidden ? RfqEvent.INVITATION_SIZE_HIDDEN : 0, rfqId, 0,
                instrumentId, side, 0, quantity, 0, 0, 0, expireTimeMs, quoteType, "", 0L, 0, 0L, 0, 0L, groupIndex,
                groupSize, counterparty));
    }

    /// The invitation to a dealer: QuoteRequest, with the QuoteType the requester asked for
    /// (T-0342).
    ///
    /// @param dealer the dealer
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param side the requester's side (0 buy, 1 sell, 2 two-way)
    /// @param quantity the requested quantity
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock)
    /// @param quoteType what the requester asked for: 1 tradeable quotes, 0 indicative ones as well
    public void publishInvitation(final int dealer, final long rfqId, final int instrumentId, final int side,
            final long quantity, final long expireTimeMs, final int quoteType) {
        publish(new Event(RfqEvent.INVITATION, dealer, 0, rfqId, 0, instrumentId, side, 0, quantity,
                0, 0, 0, expireTimeMs, quoteType, "", 0L, 0, 0L, 0, 0L));
    }

    /// The status of a quote, or of a message about one: QuoteStatusReport with QuoteID.
    ///
    /// @param targetSessionId the dealer or the requester
    /// @param rfqId the RFQ
    /// @param quoteId the quote, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param text the reason, or `null`
    public void publishQuoteStatusUpdate(final int targetSessionId, final long rfqId,
            final long quoteId, final int quoteStatus, final @Nullable String text) {
        publish(new Event(RfqEvent.QUOTE_STATUS, targetSessionId, quoteStatus, rfqId, quoteId, 0, 0, 0, 0,
                0, 0, 0, 0, -1, text != null ? text : "", 0L, 0, 0L, 0, 0L));
    }

    /// A refusal of a message about an RFQ: QuoteStatusReport, QuoteStatus 5, with the reason.
    ///
    /// @param targetSessionId the session whose message was refused
    /// @param rfqId the RFQ
    /// @param text the reason
    public void publishQuoteReject(final int targetSessionId, final long rfqId, final String text) {
        publishQuoteStatusUpdate(targetSessionId, rfqId, 0, QS_REJECTED, text);
    }

    /// T-0357 (Feature 011 design "Counters"): a QuoteStatusReport about a counter, to its requester (its
    /// counter's QuoteRespID, from `responseRef`, in QuoteRespID 693) or to the countered dealer.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the countered quote, or 0 for a report about the RFQ
    /// @param quoteStatus the QuoteStatus (297)
    /// @param text the reason
    /// @param responseRef the session layer's reference of the requester's counter, or 0
    public void publishCounterStatus(final int targetSessionId, final long rfqId, final long quoteId,
            final int quoteStatus, final String text, final long responseRef) {
        publish(new Event(RfqEvent.QUOTE_STATUS, targetSessionId, quoteStatus, rfqId, quoteId, 0, 0, 0, 0,
                0, 0, 0, 0, -1, text, responseRef, 0, 0L, 0, 0L));
    }

    /// T-0357: the counter passed on to the countered dealer: QuoteResponse, QuoteRespType 2.
    ///
    /// @param dealer the countered dealer
    /// @param rfqId the RFQ
    /// @param quoteId the countered quote
    /// @param instrumentId the instrument
    /// @param side the side the counter trades, 0 buy or 1 sell (T-0312: a two-way request's named side)
    /// @param price the counter's price, Price (44): its offer on a buy, its bid on a sell
    /// @param offer 0 (T-0312: a two-way counter names its side and carries one price)
    /// @param quantity the size the quote trades, or 0 where the RFQ hides the size
    public void publishCounter(final int dealer, final long rfqId, final long quoteId, final int instrumentId,
            final int side, final long price, final long offer, final long quantity) {
        publish(new Event(RfqEvent.DEALER_NOTICE, dealer, RESP_COUNTER, rfqId, quoteId, instrumentId, side, price,
                quantity, offer, 0, 0, 0, -1, "Counter", 0L, 0, 0L, 0, 0L));
    }

    /// A dealer's quote shown to the requester: Quote.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteId the venue's quote id
    /// @param instrumentId the instrument
    /// @param bid the bid, or 0
    /// @param offer the offer, or 0
    /// @param size the quoted size, at both sides
    /// @param quoteType the QuoteType (0 indicative, 1 tradeable)
    /// @param validUntilMs the quote's own expiry, or 0
    public void publishQuotePresented(final int requester, final long rfqId, final long quoteId,
            final int instrumentId, final long bid, final long offer, final long size, final int quoteType,
            final long validUntilMs) {
        publishQuotePresented(requester, rfqId, quoteId, instrumentId, bid, offer, size, quoteType, validUntilMs, 0);
    }

    /// T-0313: as [#publishQuotePresented(int, long, long, int, long, long, long, int, long)], naming
    /// the dealer when the RFQ's disclosure model names it while quoting.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteId the venue's quote id
    /// @param instrumentId the instrument
    /// @param bid the bid, or 0
    /// @param offer the offer, or 0
    /// @param size the quoted size, at both sides
    /// @param quoteType the QuoteType (0 indicative, 1 tradeable)
    /// @param validUntilMs the quote's own expiry, or 0
    /// @param counterparty the dealer's participant id, or 0 to name no one
    public void publishQuotePresented(final int requester, final long rfqId, final long quoteId,
            final int instrumentId, final long bid, final long offer, final long size, final int quoteType,
            final long validUntilMs, final int counterparty) {
        publishQuotePresented(requester, rfqId, quoteId, instrumentId, bid, offer, size, quoteType, validUntilMs,
                counterparty, 0L);
    }

    /// T-0357: as [#publishQuotePresented(int, long, long, int, long, long, long, int, long, int)], for a
    /// re-quote answering the requester's counter, whose reference `responseRef` names (QuoteRespID 693).
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteId the venue's quote id
    /// @param instrumentId the instrument
    /// @param bid the bid, or 0
    /// @param offer the offer, or 0
    /// @param size the quoted size, at both sides
    /// @param quoteType the QuoteType
    /// @param validUntilMs the quote's own expiry, or 0
    /// @param counterparty the dealer's participant id, or 0 to name no one
    /// @param responseRef the session layer's reference of the counter answered, or 0
    public void publishQuotePresented(final int requester, final long rfqId, final long quoteId,
            final int instrumentId, final long bid, final long offer, final long size, final int quoteType,
            final long validUntilMs, final int counterparty, final long responseRef) {
        publishQuotePresented(requester, rfqId, quoteId, instrumentId, bid, offer, size, size, quoteType,
                validUntilMs, counterparty, responseRef);
    }

    /// T-0358: as [#publishQuotePresented(int, long, long, int, long, long, long, int, long, int, long)], with
    /// each side's size as the dealer stated it (0 where it stated none), where that wrote one size at both.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteId the venue's quote id
    /// @param instrumentId the instrument
    /// @param bid the bid, or 0
    /// @param offer the offer, or 0
    /// @param bidSize the size stated at the bid, or 0
    /// @param offerSize the size stated at the offer, or 0
    /// @param quoteType the QuoteType
    /// @param validUntilMs the quote's own expiry, or 0
    /// @param counterparty the dealer's participant id, or 0 to name no one
    /// @param responseRef the session layer's reference of the counter answered, or 0
    public void publishQuotePresented(final int requester, final long rfqId, final long quoteId,
            final int instrumentId, final long bid, final long offer, final long bidSize, final long offerSize,
            final int quoteType, final long validUntilMs, final int counterparty, final long responseRef) {
        publish(new Event(RfqEvent.QUOTE_PRESENTED, requester, 0, rfqId, quoteId, instrumentId, 0, bid,
                Math.max(bidSize, offerSize), offer, bid > 0 ? bidSize : 0, offer > 0 ? offerSize : 0, validUntilMs,
                quoteType, "", responseRef, 0, 0L, 0,
                0L, 0, 0, counterparty));
    }

    /// A fill: ExecutionReport.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote traded
    /// @param instrumentId the instrument
    /// @param side the target's side (0 buy, 1 sell)
    /// @param price the price
    /// @param quantity the quantity
    public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final long price, final long quantity) {
        publishTradeExecuted(targetSessionId, rfqId, quoteId, instrumentId, side, price, quantity, 0L, 0L, 0);
    }

    /// A fill: ExecutionReport. T-0303: `responseRef` names the requester's acceptance it answers.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote traded
    /// @param instrumentId the instrument
    /// @param side the target's side (0 buy, 1 sell)
    /// @param price the price
    /// @param quantity the quantity
    /// @param responseRef the session layer's reference of the acceptance, or 0 (the dealer's fill,
    ///     or AUTO_BEST)
    /// @param tradeId the trade's id ([#nextTradeId]), the same on both legs (ADR 048)
    /// @param accountId the target's account (T-0307), 0 when none
    public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final long price, final long quantity, final long responseRef,
            final long tradeId, final int accountId) {
        publishTradeExecuted(targetSessionId, rfqId, quoteId, instrumentId, side, price, quantity, responseRef,
                tradeId, accountId, 0);
    }

    /// T-0313: as [#publishTradeExecuted(int, long, long, int, int, long, long, long, long, int)],
    /// naming the other side when the RFQ's disclosure model names it on the fill.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote traded
    /// @param instrumentId the instrument
    /// @param side the target's side (0 buy, 1 sell)
    /// @param price the price
    /// @param quantity the quantity
    /// @param responseRef the session layer's reference of the acceptance, or 0
    /// @param tradeId the trade's id, the same on both legs
    /// @param accountId the target's account, 0 when none
    /// @param counterparty the other side's participant id, or 0 to name no one
    public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final long price, final long quantity, final long responseRef,
            final long tradeId, final int accountId, final int counterparty) {
        publishTradeExecuted(targetSessionId, rfqId, quoteId, instrumentId, side, price, quantity, responseRef,
                tradeId, accountId, counterparty, 0L);
    }

    /// ADR 065 (T-0310): as [#publishTradeExecuted(int, long, long, int, int, long, long, long, long, int, int)],
    /// the leg carrying the risk check its trade passed.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote traded
    /// @param instrumentId the instrument
    /// @param side the target's side (0 buy, 1 sell)
    /// @param price the price
    /// @param quantity the quantity
    /// @param responseRef the reference of the acceptance, or 0
    /// @param tradeId the trade's id, the same on both legs
    /// @param accountId the target's account, 0 when none
    /// @param counterparty the other side's participant id, or 0 to name no one
    /// @param checkId the risk check the trade passed, or 0
    public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final long price, final long quantity, final long responseRef,
            final long tradeId, final int accountId, final int counterparty, final long checkId) {
        publishTradeExecuted(targetSessionId, rfqId, quoteId, instrumentId, side, price, quantity, responseRef,
                tradeId, accountId, counterparty, checkId, NotionalBasis.DEFAULT);
    }

    /// ADR 067 (T-0617, section 10): as
    /// [#publishTradeExecuted(int, long, long, int, int, long, long, long, long, int, int, long)], the leg carrying
    /// the RFQ's notional basis, as the request's terms gave it.
    ///
    /// @param targetSessionId the requester or the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the venue's id of the quote traded
    /// @param instrumentId the instrument
    /// @param side the target's side (0 buy, 1 sell)
    /// @param price the price
    /// @param quantity the quantity
    /// @param responseRef the reference of the acceptance, or 0
    /// @param tradeId the trade's id, the same on both legs
    /// @param accountId the target's account, 0 when none
    /// @param counterparty the other side's participant id, or 0 to name no one
    /// @param checkId the risk check the trade passed, or 0
    /// @param basis the RFQ's notional basis
    public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final long price, final long quantity, final long responseRef,
            final long tradeId, final int accountId, final int counterparty, final long checkId,
            final NotionalBasis basis) {
        publish(new Event(RfqEvent.TRADE_EXECUTED, targetSessionId, 0, rfqId, quoteId, instrumentId, side, price,
                quantity, 0, 0, 0, 0, -1, "", responseRef, 0, tradeId, accountId, commandTimeMs, 0, 0, counterparty,
                0L, checkId, basis));
    }

    /// ADR 065 (T-0310, section 6): the engine asks the requester's gateway to check a trade it holds,
    /// journal-only ([RfqEvent#RISK_CHECK]): never sent to a client, its target 0.
    ///
    /// @param check the check: its id, RFQ, quote and instrument
    /// @param requester the requester's leg
    /// @param dealer the dealer's leg
    public void publishRiskCheck(final RiskCheckIds check, final RiskLeg requester, final RiskLeg dealer) {
        if (!leaseManager.isHeld() && replayJournal == null) {
            return; // standby -- suppress output
        }
        emit(new RiskEvent(RfqEvent.RISK_CHECK, check.checkId(), check.rfqId(), check.quoteId(),
            check.instrumentId(), 0, requester, dealer));
    }

    /// ADR 065 (T-0310, section 6): a pending risk check ended, journal-only ([RfqEvent#RISK_RESOLVED]).
    ///
    /// @param checkId the check
    /// @param rfqId its RFQ
    /// @param outcome [RfqEvent#RISK_TRADED], [RfqEvent#RISK_REFUSED] or [RfqEvent#RISK_ENDED]
    public void publishRiskResolved(final long checkId, final long rfqId, final int outcome) {
        if (!leaseManager.isHeld() && replayJournal == null) {
            return; // standby -- suppress output
        }
        emit(new RiskEvent(RfqEvent.RISK_RESOLVED, checkId, rfqId, 0L, 0, outcome, RiskLeg.NONE, RiskLeg.NONE));
    }

    /// T-0307 (ADR 049): the end of a business date, journal-only: settlement dates RFQ trades by it.
    ///
    /// @param yyyymmdd the business date
    public void publishEodCut(final long yyyymmdd) {
        publishEodCut(yyyymmdd, 0L);
    }

    /// ADR 067 (T-0617, section 6): the end of a business date, journal-only, carrying the cut's venue command id
    /// in [RfqEvent#tradeId] (0 for none).
    ///
    /// @param yyyymmdd the business date
    /// @param venueCommandId the cut's venue command id, 0 for none
    public void publishEodCut(final long yyyymmdd, final long venueCommandId) {
        publish(new Event(RfqEvent.EOD_CUT, 0, 0, 0, 0, 0, 0, yyyymmdd, 0, 0, 0, 0, 0, -1, "", 0L, 0, venueCommandId,
                0, 0L));
    }

    /// The RFQ ended without a trade, told to the requester: QuoteStatusReport without QuoteID.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteStatus 7 (Expired), 4 (Canceled All: the requester passed) or 6 (Removed from
    ///     Market: the venue ended it)
    /// @param text the reason
    public void publishRfqEnded(final int requester, final long rfqId, final int quoteStatus, final String text) {
        publish(new Event(RfqEvent.RFQ_ENDED, requester, quoteStatus, rfqId, 0, 0, 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L, 0, 0L, 0, 0L));
    }

    /// T-0351: the RFQ ended, told to an invited dealer that has no quote on it: QuoteStatusReport
    /// with the venue's RFQ id as QuoteReqID and as QuoteID. FIX 4.4's QuoteResponse names no RFQ,
    /// only a quote, so it goes only to dealers with a quote.
    ///
    /// @param dealer the dealer
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param quoteStatus 7 (Expired), 4 (Canceled All: the requester passed) or 6 (Removed from
    ///     Market: it traded, or the venue ended it)
    /// @param text the reason
    public void publishDealerRfqEnded(final int dealer, final long rfqId, final int instrumentId,
            final int quoteStatus, final String text) {
        publish(new Event(RfqEvent.RFQ_ENDED, dealer, quoteStatus, rfqId, 0, instrumentId, 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L, 0, 0L, 0, 0L));
    }

    /// ADR 048: an RFQ open at a restart ended, told to a participant by its participant id (its
    /// session of the last run is gone): to the requester the RFQ's end (QuoteStatusReport, QuoteStatus
    /// 6), to an invited dealer the RFQ's end as T-0351 tells a dealer without a quote.
    ///
    /// @param participantId the participant
    /// @param rfqId the RFQ
    /// @param instrumentId the instrument
    /// @param dealer whether it is an invited dealer rather than the requester
    /// @param text the reason
    public void publishRestartEnded(final int participantId, final long rfqId, final int instrumentId,
            final boolean dealer, final String text) {
        publish(new Event(RfqEvent.RFQ_ENDED, 0, QS_REMOVED_FROM_MARKET, rfqId, 0, instrumentId, dealer ? 1 : 0, 0, 0,
                0, 0, 0, 0, -1, text, 0L, participantId, 0L, 0, 0L));
    }

    /// ADR 048: a record, in the journal only, of what a disconnect or the restart ended for a
    /// participant ([RfqEvent#ENDED_RECORD]); never sent.
    ///
    /// @param participantId the participant
    /// @param rfqId the RFQ
    /// @param quoteId the quote withdrawn, or 0
    /// @param instrumentId the instrument
    /// @param dealer whether the participant was the RFQ's dealer
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the quote's size, or 0
    /// @param text the reason
    public void publishEndedRecord(final int participantId, final long rfqId, final long quoteId,
            final int instrumentId, final boolean dealer, final long bid, final long offer, final long size,
            final String text) {
        publishEndedRecord(participantId, rfqId, quoteId, instrumentId, dealer, bid, offer, size, size, text);
    }

    /// T-0358: as [#publishEndedRecord(int, long, long, int, boolean, long, long, long, String)], with each
    /// side's stated size, in the event's BidSize and OfferSize (written 0 before T-0358, when the one
    /// size was the quantity).
    ///
    /// @param participantId the participant the record belongs to
    /// @param rfqId the RFQ
    /// @param quoteId the quote, or 0 for the requester's RFQ
    /// @param instrumentId the instrument
    /// @param dealer whether the record is a dealer's quote
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param bidSize the size stated at the bid, or 0
    /// @param offerSize the size stated at the offer, or 0
    /// @param text the reason it ended
    public void publishEndedRecord(final int participantId, final long rfqId, final long quoteId,
            final int instrumentId, final boolean dealer, final long bid, final long offer, final long bidSize,
            final long offerSize, final String text) {
        publish(new Event(RfqEvent.ENDED_RECORD, 0, 0, rfqId, quoteId, instrumentId, dealer ? 1 : 0, bid,
                Math.max(bidSize, offerSize), offer, bidSize, offerSize, 0, -1, text, 0L, participantId, 0L, 0, 0L));
    }

    /// A quote's own validity passed: QuoteStatusReport with QuoteID, QuoteStatus 7.
    ///
    /// @param targetSessionId the dealer or the requester
    /// @param rfqId the RFQ
    /// @param quoteId the quote
    public void publishQuoteExpired(final int targetSessionId, final long rfqId, final long quoteId) {
        publish(new Event(RfqEvent.QUOTE_EXPIRED, targetSessionId, QS_EXPIRED, rfqId, quoteId, 0, 0, 0, 0,
                0, 0, 0, 0, -1, "", 0L, 0, 0L, 0, 0L));
    }

    /// The outcome, or a counter, told to a dealer: QuoteResponse.
    ///
    /// @param dealer the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the dealer's quote, or 0 when it had none
    /// @param instrumentId the instrument
    /// @param quoteRespType the QuoteRespType (2 counter, 3 expired, 4 cover, 5 done away, 6 pass)
    /// @param bid the counter's bid, or a price the feedback level gives; 0 when none
    /// @param offer the counter's offer; 0 when none
    /// @param text the reason, or empty
    public void publishDealerNotice(final int dealer, final long rfqId, final long quoteId, final int instrumentId,
            final int quoteRespType, final long bid, final long offer, final String text) {
        publishDealerNotice(dealer, rfqId, quoteId, instrumentId, quoteRespType, bid, offer, text, 0);
    }

    /// T-0312: as [#publishDealerNotice(int, long, long, int, int, long, long, String)], with the side the
    /// requester traded (0 buy, 1 sell), which a cover or done-away notice carrying the traded price names.
    ///
    /// @param dealer the dealer
    /// @param rfqId the RFQ
    /// @param quoteId the dealer's quote, or 0 when it had none
    /// @param instrumentId the instrument
    /// @param quoteRespType the QuoteRespType (2 counter, 3 expired, 4 cover, 5 done away, 6 pass)
    /// @param bid the counter's bid, or a price the feedback level gives; 0 when none
    /// @param offer the counter's offer; 0 when none
    /// @param text the reason, or empty
    /// @param tradedSide the side the requester traded, 0 buy or 1 sell
    public void publishDealerNotice(final int dealer, final long rfqId, final long quoteId, final int instrumentId,
            final int quoteRespType, final long bid, final long offer, final String text, final int tradedSide) {
        publish(new Event(RfqEvent.DEALER_NOTICE, dealer, quoteRespType, rfqId, quoteId, instrumentId, tradedSide,
                bid, 0, offer, 0, 0, 0, -1, text, 0L, 0, 0L, 0, 0L));
    }

    /// T-0303: a live quote reported to a QuoteStatusRequest: QuoteStatusReport echoing the
    /// request's QuoteStatusReqID. With `quoteId` 0 and QuoteStatus 9 it says there is none.
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the quote's size, or 0
    /// @param requestRef the session layer's reference of the request
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long size,
            final long requestRef) {
        publishStatusReport(targetSessionId, rfqId, quoteId, instrumentId, quoteStatus, bid, offer, size, 0L, "",
                requestRef);
    }

    /// T-0363: an answer to a QuoteStatusRequest about an open RFQ (`quoteId` 0) or about what a
    /// disconnect ended, with when quoting closes and the reason.
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0 for a report about the whole RFQ
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the quote's size, or 0
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock), or 0
    /// @param text the reason, or empty
    /// @param requestRef the session layer's reference of the request
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long size,
            final long expireTimeMs, final String text, final long requestRef) {
        publishStatusReport(targetSessionId, rfqId, quoteId, instrumentId, quoteStatus, bid, offer, size,
                expireTimeMs, text, requestRef, 0);
    }

    /// T-0313: as [#publishStatusReport(int, long, long, int, int, long, long, long, long, String, long)],
    /// naming the other side when the answer restates what the RFQ's disclosure model names while
    /// quoting: a dealer's quote to the requester, the request to a dealer.
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0 for a report about the whole RFQ
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the quote's size, or 0
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock), or 0
    /// @param text the reason, or empty
    /// @param requestRef the session layer's reference of the request
    /// @param counterparty the other side's participant id, or 0 to name no one
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long size,
            final long expireTimeMs, final String text, final long requestRef, final int counterparty) {
        publishStatusReport(targetSessionId, rfqId, quoteId, instrumentId, quoteStatus, bid, offer, size,
                expireTimeMs, text, requestRef, counterparty, 0L);
    }

    /// T-0357: as [#publishStatusReport(int, long, long, int, int, long, long, long, long, String, long, int)],
    /// with the counter's price on a dealer's answer about its countered quote (Price, 44).
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0 for a report about the whole RFQ
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the quote's size, or 0
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock), or 0
    /// @param text the reason, or empty
    /// @param requestRef the session layer's reference of the request
    /// @param counterparty the other side's participant id, or 0 to name no one
    /// @param counterPrice the counter's price, or 0
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long size,
            final long expireTimeMs, final String text, final long requestRef, final int counterparty,
            final long counterPrice) {
        publishStatusReport(targetSessionId, rfqId, quoteId, instrumentId, quoteStatus, bid, offer, size,
                expireTimeMs, text, requestRef, counterparty, counterPrice, 0);
    }

    /// T-0312: as [#publishStatusReport(int, long, long, int, int, long, long, long, long, String, long, int,
    /// long)], with the side the counter trades (0 buy, 1 sell), which goes with its price.
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0 for a report about the whole RFQ
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param size the size the dealer stated, or 0
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock), or 0
    /// @param text the reason, or empty
    /// @param requestRef the session layer's reference of the request
    /// @param counterparty the other side's participant id, or 0 to name no one
    /// @param counterPrice the counter's price, or 0
    /// @param counterSide the side the counter trades, 0 buy or 1 sell; 0 without a counter
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long size,
            final long expireTimeMs, final String text, final long requestRef, final int counterparty,
            final long counterPrice, final int counterSide) {
        publishStatusReport(targetSessionId, rfqId, quoteId, instrumentId, quoteStatus, bid, offer, size, size,
                expireTimeMs, text, requestRef, counterparty, counterPrice, counterSide);
    }

    /// T-0358: as [#publishStatusReport(int, long, long, int, int, long, long, long, long, String, long, int,
    /// long, int)], with each side's size as the dealer stated it (0 where it stated none), where that wrote
    /// one size at both.
    ///
    /// @param targetSessionId the session that asked (as requester or dealer)
    /// @param rfqId the RFQ, or 0
    /// @param quoteId the quote, or 0 for a report about the whole RFQ
    /// @param instrumentId the instrument, or 0
    /// @param quoteStatus the QuoteStatus (297)
    /// @param bid the quote's bid, or 0
    /// @param offer the quote's offer, or 0
    /// @param bidSize the size stated at the bid, or 0
    /// @param offerSize the size stated at the offer, or 0
    /// @param expireTimeMs when quoting closes (epoch ms, venue clock), or 0
    /// @param text the reason, or empty
    /// @param requestRef the session layer's reference of the request
    /// @param counterparty the other side's participant id, or 0 to name no one
    /// @param counterPrice the counter's price, or 0
    /// @param counterSide the side the counter trades, 0 buy or 1 sell; 0 without a counter
    public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
            final int instrumentId, final int quoteStatus, final long bid, final long offer, final long bidSize,
            final long offerSize, final long expireTimeMs, final String text, final long requestRef,
            final int counterparty, final long counterPrice, final int counterSide) {
        publish(new Event(RfqEvent.STATUS_REPORT, targetSessionId, quoteStatus, rfqId, quoteId, instrumentId,
                counterSide,
                bid, Math.max(bidSize, offerSize), offer, bid > 0 ? bidSize : 0, offer > 0 ? offerSize : 0,
                expireTimeMs, -1, text, requestRef, 0, 0L, 0, 0L, 0, 0, counterparty, counterPrice));
    }

    /// T-0303: the requester's acceptance of a quote is refused: ExecutionReport, ExecType 8.
    ///
    /// @param requester the requester's session
    /// @param rfqId the RFQ
    /// @param quoteId the quote it named, or 0
    /// @param instrumentId the instrument
    /// @param side the requester's side (0 buy, 1 sell, 2 two-way)
    /// @param text the reason
    /// @param responseRef the session layer's reference of the acceptance refused, or 0
    public void publishResponseRejected(final int requester, final long rfqId, final long quoteId,
            final int instrumentId, final int side, final String text, final long responseRef) {
        publish(new Event(RfqEvent.RESPONSE_REJECTED, requester, 0, rfqId, quoteId, instrumentId, side, 0, 0,
                0, 0, 0, 0, -1, text, responseRef, 0, 0L, 0, 0L));
    }

    /// T-0303 (Feature 011 Rule DC-3): the quotes of a dealer that disconnected are withdrawn; the
    /// session layer may let it log on again.
    ///
    /// @param dealer the dealer
    public void publishWithdrawalsDone(final int dealer) {
        publish(new Event(RfqEvent.WITHDRAWALS_DONE, dealer, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, -1, "", 0L, 0, 0L, 0,
                0L));
    }

    /// T-0309 (RQ-9, Feature 011 design "Journaled once, when the RFQ is released"): an RFQ's
    /// best-execution record, journal-only ([RfqEvent#BEST_EXECUTION]): never sent, so its target and
    /// participant id are 0, and not through the participant stamping and away-dealer test of the other
    /// events. One event object, reused, carries the view: the journal encodes it at once, or copies it
    /// (a journal that keeps events as objects). Nothing is journaled without the lease.
    ///
    /// @param view the record
    public void publishBestExecution(final RfqBestExecutionView view) {
        if (!leaseManager.isHeld() && replayJournal == null) {
            return; // standby -- suppress output
        }
        bestExecutionEvent.view = view;
        emit(bestExecutionEvent);
    }

    /// T-0305 (api-contracts "RFQ over FIX 4.4", 10): which targets are dealers that are away. No RFQ
    /// message but an ExecutionReport is published to one, so none can wait for its next session.
    ///
    /// @param awayDealerArg whether a target is a dealer that is away
    public void setAwayDealer(final IntPredicate awayDealerArg) {
        this.awayDealer = awayDealerArg;
    }

    private void publish(final Event event) {
        if (!leaseManager.isHeld() && replayJournal == null) {
            return; // standby -- suppress output
        }
        int type = event.eventType();
        if (type != RfqEvent.TRADE_EXECUTED && type != RfqEvent.RESPONSE_REJECTED
                && type != RfqEvent.WITHDRAWALS_DONE && type != RfqEvent.ENDED_RECORD
                && awayDealer.test(event.targetSessionId())) {
            return;
        }
        // ADR 048: the journal never drops; the writer waits only when a reader is a whole ring behind.
        // ADR 065: the target named is the engine's participant; the event goes to its live session.
        int named = event.targetSessionId();
        int participant = event.participantId() != 0 ? event.participantId() : participantOf.applyAsInt(named);
        int target = named != 0 ? targetOf.applyAsInt(named) : 0;
        emit(participant == event.participantId() && target == named ? event
                : event.withTarget(target, participant));
    }

    /// ADR 065 (section 5): every event goes here: appended, or while a replay is under way compared with the
    /// journal's next event (appended once the journal has no more).
    private void emit(final RfqEvent event) {
        RfqEventReader replay = replayJournal;
        if (replay != null && !replayPastEnd) {
            RfqEvent journaled = replay.poll();
            if (journaled != null) {
                replayCompared++;
                if (!comparator.same(event, journaled)) {
                    throw new RfqReplayMismatchException("The replay of RFQ command " + commandSeqNo
                        + " made event type " + event.eventType() + " (RFQ " + event.rfqId() + ") where the journal "
                        + "holds event type " + journaled.eventType() + " (RFQ " + journaled.rfqId()
                        + ") at position " + replay.position());
                }
                return;
            }
            replayPastEnd = true;
        }
        if (!leaseManager.isHeld()) {
            return; // standby: a replay compares, but writes nothing
        }
        if (replay != null) {
            replayWritten++;
        }
        journal.append(event);
    }

    /// T-0309: the reused [RfqEvent#BEST_EXECUTION] event: the record's RFQ, instrument and end, the
    /// record itself; everything else 0.
    private static final class BestExecutionEvent implements RfqEvent {
        private @Nullable RfqBestExecutionView view;

        @Override public int eventType() { return RfqEvent.BEST_EXECUTION; }
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long rfqId() { return view != null ? view.rfqId() : 0L; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return view != null ? view.instrumentId() : 0; }
        @Override public int side() { return 0; }
        @Override public long price() { return 0L; }
        @Override public long quantity() { return 0L; }
        @Override public long transactTimeMs() { return view != null ? view.endTimeMs() : 0L; }
        @Override public @Nullable RfqBestExecutionView bestExecution() { return view; }
    }

    /// ADR 065: a journal-only record of the engine's ([RfqEvent#PARTICIPANT], [RfqEvent#RFQ_CONTEXT]): never
    /// sent, so its target is 0.
    ///
    /// @param eventType the record's type
    /// @param participantId the participant number
    /// @param text the CompID, or the client's id
    /// @param commandSeqNo the command's number (a context record), or 0
    /// @param venueId the venue id the command was given, or 0
    /// @param clientIdKind which id the client sent, or 0
    /// @param rfqId the RFQ, or 0
    record RecordEvent(int eventType, int participantId, String text, long commandSeqNo, long venueId,
                       int clientIdKind, long rfqId) implements RfqEvent {
        @Override public int targetSessionId() { return 0; }
        @Override public int status() { return 0; }
        @Override public long quoteId() { return 0L; }
        @Override public int instrumentId() { return 0; }
        @Override public int side() { return 0; }
        @Override public long price() { return 0L; }
        @Override public long quantity() { return 0L; }
    }

    /// ADR 065: what names a risk check on its record.
    ///
    /// @param checkId the check's id
    /// @param rfqId the RFQ
    /// @param quoteId the quote the trade is on
    /// @param instrumentId the instrument
    record RiskCheckIds(long checkId, long rfqId, long quoteId, int instrumentId) { }

    /// ADR 065: one leg of a trade a risk check is asked about.
    ///
    /// @param participant the side's RFQ participant number
    /// @param firmId its firm, 0 when none
    /// @param accountId its account, 0 when none
    /// @param side the side it takes, 0 buy or 1 sell
    /// @param price the price, fixed-point
    /// @param quantity the quantity
    record RiskLeg(int participant, int firmId, int accountId, int side, long price, long quantity) {
        /// No leg.
        static final RiskLeg NONE = new RiskLeg(0, 0, 0, 0, 0L, 0L);
    }

    /// ADR 065: a journal-only risk record ([RfqEvent#RISK_CHECK], [RfqEvent#RISK_RESOLVED]); never sent, so
    /// its target is 0. The requester's leg in the main fields, the dealer's in the counterparty fields.
    ///
    /// @param eventType the record's type
    /// @param checkId the check
    /// @param rfqId the RFQ
    /// @param quoteId the quote, or 0
    /// @param instrumentId the instrument, or 0
    /// @param status a resolution's outcome, or 0
    /// @param requester the requester's leg
    /// @param dealer the dealer's leg
    record RiskEvent(int eventType, long checkId, long rfqId, long quoteId, int instrumentId, int status,
                     RiskLeg requester, RiskLeg dealer) implements RfqEvent {
        @Override public int targetSessionId() { return 0; }
        @Override public int side() { return requester.side(); }
        @Override public long price() { return requester.price(); }
        @Override public long quantity() { return requester.quantity(); }
        @Override public int participantId() { return requester.participant(); }
        @Override public int firmId() { return requester.firmId(); }
        @Override public int accountId() { return requester.accountId(); }
        @Override public int counterpartySide() { return dealer.side(); }
        @Override public long counterpartyPrice() { return dealer.price(); }
        @Override public long counterpartyQuantity() { return dealer.quantity(); }
        @Override public int counterpartyId() { return dealer.participant(); }
        @Override public int counterpartyFirmId() { return dealer.firmId(); }
        @Override public int counterpartyAccountId() { return dealer.accountId(); }
    }

    /// One event, as published.
    ///
    /// @param eventType the event type
    /// @param targetSessionId the target
    /// @param status the FIX code
    /// @param rfqId the RFQ
    /// @param quoteId the quote, or 0
    /// @param instrumentId the instrument, or 0
    /// @param side the side
    /// @param price the bid or single price
    /// @param quantity the quantity
    /// @param offerPrice the offer
    /// @param bidSize the size at the bid
    /// @param offerSize the size at the offer
    /// @param expireTimeMs the expiry
    /// @param quoteType the QuoteType, or -1
    /// @param text the text
    /// @param requestRef the reference of the request answered, or 0
    /// @param participantId the target's participant id, or 0 (ADR 048)
    /// @param tradeId the trade's id on a fill, or 0 (ADR 048)
    /// @param accountId the target's account on a fill, or 0 (T-0307)
    /// @param transactTimeMs the venue time of a fill's command, or 0 (T-0307)
    /// @param groupIndex the event's place in its group (T-0355), 0 when not grouped
    /// @param groupSize its group's size (T-0355), 0 when not grouped
    /// @param counterpartyId the counterparty the message names (T-0313), 0 when none
    /// @param counterPrice a counter's price on a dealer's status answer (T-0357), 0 when none
    /// @param checkId the risk check a fill's trade passed (ADR 065), 0 when none
    /// @param notionalBasis a fill's notional basis, the RFQ's (ADR 067); the default on every other event
    record Event(
            int eventType,
            int targetSessionId,
            int status,
            long rfqId,
            long quoteId,
            int instrumentId,
            int side,
            long price,
            long quantity,
            long offerPrice,
            long bidSize,
            long offerSize,
            long expireTimeMs,
            int quoteType,
            String text,
            long requestRef,
            int participantId,
            long tradeId,
            int accountId,
            long transactTimeMs,
            int groupIndex,
            int groupSize,
            int counterpartyId,
            long counterPrice,
            long checkId,
            NotionalBasis notionalBasis) implements RfqEvent {

        /// An event on the default notional basis (ADR 067).
        Event(final int eventTypeArg, final int targetSessionIdArg, final int statusArg, final long rfqIdArg,
              final long quoteIdArg, final int instrumentIdArg, final int sideArg, final long priceArg,
              final long quantityArg, final long offerPriceArg, final long bidSizeArg, final long offerSizeArg,
              final long expireTimeMsArg, final int quoteTypeArg, final String textArg, final long requestRefArg,
              final int participantIdArg, final long tradeIdArg, final int accountIdArg,
              final long transactTimeMsArg, final int groupIndexArg, final int groupSizeArg,
              final int counterpartyIdArg, final long counterPriceArg, final long checkIdArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    textArg, requestRefArg, participantIdArg, tradeIdArg, accountIdArg, transactTimeMsArg,
                    groupIndexArg, groupSizeArg, counterpartyIdArg, counterPriceArg, checkIdArg,
                    NotionalBasis.DEFAULT);
        }

        /// An event carrying no risk check (ADR 065).
        Event(final int eventTypeArg, final int targetSessionIdArg, final int statusArg, final long rfqIdArg,
              final long quoteIdArg, final int instrumentIdArg, final int sideArg, final long priceArg,
              final long quantityArg, final long offerPriceArg, final long bidSizeArg, final long offerSizeArg,
              final long expireTimeMsArg, final int quoteTypeArg, final String textArg, final long requestRefArg,
              final int participantIdArg, final long tradeIdArg, final int accountIdArg,
              final long transactTimeMsArg, final int groupIndexArg, final int groupSizeArg,
              final int counterpartyIdArg, final long counterPriceArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    textArg, requestRefArg, participantIdArg, tradeIdArg, accountIdArg, transactTimeMsArg,
                    groupIndexArg, groupSizeArg, counterpartyIdArg, counterPriceArg, 0L);
        }

        /// An event carrying no counter's price (T-0357).
        Event(final int eventTypeArg, final int targetSessionIdArg, final int statusArg, final long rfqIdArg,
              final long quoteIdArg, final int instrumentIdArg, final int sideArg, final long priceArg,
              final long quantityArg, final long offerPriceArg, final long bidSizeArg, final long offerSizeArg,
              final long expireTimeMsArg, final int quoteTypeArg, final String textArg, final long requestRefArg,
              final int participantIdArg, final long tradeIdArg, final int accountIdArg,
              final long transactTimeMsArg, final int groupIndexArg, final int groupSizeArg,
              final int counterpartyIdArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    textArg, requestRefArg, participantIdArg, tradeIdArg, accountIdArg, transactTimeMsArg,
                    groupIndexArg, groupSizeArg, counterpartyIdArg, 0L);
        }

        /// An event naming no counterparty (T-0313).
        Event(final int eventTypeArg, final int targetSessionIdArg, final int statusArg, final long rfqIdArg,
              final long quoteIdArg, final int instrumentIdArg, final int sideArg, final long priceArg,
              final long quantityArg, final long offerPriceArg, final long bidSizeArg, final long offerSizeArg,
              final long expireTimeMsArg, final int quoteTypeArg, final String textArg, final long requestRefArg,
              final int participantIdArg, final long tradeIdArg, final int accountIdArg,
              final long transactTimeMsArg, final int groupIndexArg, final int groupSizeArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    textArg, requestRefArg, participantIdArg, tradeIdArg, accountIdArg, transactTimeMsArg,
                    groupIndexArg, groupSizeArg, 0);
        }

        /// An event of no group (T-0355).
        Event(final int eventTypeArg, final int targetSessionIdArg, final int statusArg, final long rfqIdArg,
              final long quoteIdArg, final int instrumentIdArg, final int sideArg, final long priceArg,
              final long quantityArg, final long offerPriceArg, final long bidSizeArg, final long offerSizeArg,
              final long expireTimeMsArg, final int quoteTypeArg, final String textArg, final long requestRefArg,
              final int participantIdArg, final long tradeIdArg, final int accountIdArg,
              final long transactTimeMsArg) {
            this(eventTypeArg, targetSessionIdArg, statusArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg,
                    priceArg, quantityArg, offerPriceArg, bidSizeArg, offerSizeArg, expireTimeMsArg, quoteTypeArg,
                    textArg, requestRefArg, participantIdArg, tradeIdArg, accountIdArg, transactTimeMsArg, 0, 0, 0);
        }

        @Override
        public PriceBasis priceBasis() {
            return notionalBasis.priceBasis();
        }

        @Override
        public long multiplier() {
            return notionalBasis.multiplier();
        }

        Event withTarget(final int target, final int participant) {
            return new Event(eventType, target, status, rfqId, quoteId, instrumentId, side, price, quantity,
                    offerPrice, bidSize, offerSize, expireTimeMs, quoteType, text, requestRef, participant, tradeId,
                    accountId, transactTimeMs, groupIndex, groupSize, counterpartyId, counterPrice, checkId,
                    notionalBasis);
        }
    }
}
