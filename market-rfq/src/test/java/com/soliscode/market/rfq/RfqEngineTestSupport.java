/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.Transport;
import com.soliscode.market.transport.codec.sbe.RfqCommandCodec;

/// Phase 9 — shared fixtures for `RfqEngine`-level unit tests.
///
/// The production `RfqEventPublisher.publishReject` (and friends) write to a
/// `Transport` via `transport.send(null)` — see the comment in
/// `RfqEventPublisher.publish`: it always passes `null` as the command and
/// acknowledges the wiring is incomplete. Tests that need to observe what the engine
/// *would* publish therefore subclass `RfqEventPublisher` and intercept
/// each public method, capturing the call into a list. The base-class private
/// `publish` method is never invoked because every public entry point is
/// overridden.
///
/// This file is package-private and intended only for use by other test classes in
/// `com.soliscode.market.rfq`.
final class RfqEngineTestSupport {

    private RfqEngineTestSupport() {}

    /// Mutable `RfqCommand` POJO usable as a builder. All getters return the
    /// stored field; tests can mutate before passing to `RfqEngine.onCommand`.
    static final class TestRfqCommand implements RfqCommand {
        int commandType;
        int sessionId;
        int side;
        int timerType;
        int quoteType = 0xFF; // not specified by default
        long rfqId;
        long quoteId;
        int instrumentId;
        long bidPrice;
        long askPrice;
        long bidQuantity;
        long askQuantity;
        long quantity;
        long expireTimeMs;
        int dealerId;
        long requestRef;
        int participantId;
        int firmId;
        int accountId;
        /// T-0312: the side a hit or counter names (FIX Side: 1 buy, 2 sell), 0 for none.
        int responseSide;
        int[] namedDealers = new int[0];
        /// T-0379: a line's place in the request, 0 for its index + 1.
        int lineNumber;
        /// T-0355: an RFQ list's lines (or a pass's), each as a QuoteRequest of its own.
        List<TestRfqCommand> lines = new ArrayList<>();
        /// ADR 065 (T-0310): the fields a replayable engine reads.
        String clientId = "";
        String quoteClientId = "";
        String compId = "";
        boolean firmDeals;
        @Nullable RfqInstrumentTerms terms;
        /// Each dealer firm's facts: {firm, deals (0/1), may be asked (0/1)}.
        List<int[]> dealerFirms = new ArrayList<>();
        boolean relationshipsRestricted;
        int[] allowedDealerFirms = new int[0];
        @Nullable RfqRunSettings runSettings;
        /// ADR 065 (section 6): a risk answer's fields.
        long checkId;
        int riskVerdict;
        String riskText = "";
        int blockedScopeKind;
        int blockedScopeId;
        /// ADR 066 (T-0614): the legs a risk answer answers.
        int riskLegs = RfqCommand.RISK_LEGS_BOTH;

        @Override public int  commandType()  { return commandType; }
        @Override public int  sessionId()    { return sessionId; }
        @Override public int  side()         { return side; }
        @Override public int  timerType()    { return timerType; }
        @Override public int  quoteType()    { return quoteType; }
        @Override public long rfqId()        { return rfqId; }
        @Override public long quoteId()      { return quoteId; }
        @Override public int  instrumentId() { return instrumentId; }
        @Override public long bidPrice()     { return bidPrice; }
        @Override public long askPrice()     { return askPrice; }
        @Override public long bidQuantity()  { return bidQuantity; }
        @Override public long askQuantity()  { return askQuantity; }
        @Override public long quantity()     { return quantity; }
        @Override public long expireTimeMs() { return expireTimeMs; }
        @Override public int  dealerId()     { return dealerId; }
        @Override public long requestRef()   { return requestRef; }
        @Override public int  participantId() { return participantId; }
        @Override public int  firmId()       { return firmId; }
        @Override public int  accountId()    { return accountId; }
        @Override public int  responseSide() { return responseSide; }
        @Override public int  namedDealerCount() { return namedDealers.length; }
        @Override public int  namedDealer(final int index) { return namedDealers[index]; }
        @Override public int  lineCount() { return lines.size(); }
        @Override public long lineRfqId(final int line) { return lines.get(line).rfqId; }
        @Override public int  lineInstrumentId(final int line) { return lines.get(line).instrumentId; }
        @Override public int  lineSide(final int line) { return lines.get(line).side; }
        @Override public long lineQuantity(final int line) { return lines.get(line).quantity; }
        @Override public long lineExpireTimeMs(final int line) { return lines.get(line).expireTimeMs; }
        @Override public int  lineQuoteType(final int line) { return lines.get(line).quoteType; }
        @Override public int  lineAccountId(final int line) { return lines.get(line).accountId; }
        @Override public int  lineNamedDealerCount(final int line) { return lines.get(line).namedDealers.length; }
        @Override public int  lineNumber(final int line) {
            int number = lines.get(line).lineNumber;
            return number == 0 ? line + 1 : number;
        }
        @Override public int  lineNamedDealer(final int line, final int index) {
            return lines.get(line).namedDealers[index];
        }
        @Override public CharSequence clientId() { return clientId; }
        @Override public CharSequence quoteClientId() { return quoteClientId; }
        @Override public CharSequence compId() { return compId; }
        @Override public boolean firmDeals() { return firmDeals; }
        @Override public @Nullable RfqInstrumentTerms instrumentTerms() { return lines.isEmpty() ? terms : null; }
        @Override public @Nullable RfqInstrumentTerms lineInstrumentTerms(final int line) {
            return lines.get(line).terms;
        }
        @Override public int dealerFirmCount() { return dealerFirms.size(); }
        @Override public int dealerFirmId(final int index) { return dealerFirms.get(index)[0]; }
        @Override public boolean dealerFirmDeals(final int index) { return dealerFirms.get(index)[1] != 0; }
        @Override public boolean dealerFirmMayBeAsked(final int index) { return dealerFirms.get(index)[2] != 0; }
        @Override public boolean relationshipsRestricted() { return relationshipsRestricted; }
        @Override public int allowedDealerFirmCount() { return allowedDealerFirms.length; }
        @Override public int allowedDealerFirm(final int index) { return allowedDealerFirms[index]; }
        @Override public @Nullable RfqRunSettings runSettings() { return runSettings; }
        @Override public long checkId() { return checkId; }
        @Override public int riskVerdict() { return riskVerdict; }
        @Override public String riskText() { return riskText; }
        @Override public int blockedScopeKind() { return blockedScopeKind; }
        @Override public int blockedScopeId() { return blockedScopeId; }
        @Override public int riskLegs() { return riskLegs; }

        /// ADR 065 (section 6): the gateway's answer to a risk check.
        static TestRfqCommand riskAnswer(final long checkId, final int verdict, final String text,
                                         final int scopeKind, final int scopeId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 14;
            c.checkId = checkId;
            c.riskVerdict = verdict;
            c.riskText = text;
            c.blockedScopeKind = scopeKind;
            c.blockedScopeId = scopeId;
            return c;
        }

        /// ADR 066 (T-0614): one leg's (or both legs') answer to a risk check.
        static TestRfqCommand riskAnswer(final long checkId, final int legs, final int verdict, final String text,
                                         final int scopeKind, final int scopeId) {
            TestRfqCommand c = riskAnswer(checkId, verdict, text, scopeKind, scopeId);
            c.riskLegs = legs;
            return c;
        }

        /// T-0355: an RFQ list of the requester's, `listId` its id; add lines with [#line].
        static TestRfqCommand quoteList(final long listId, final int requesterSessionId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 1; // QuoteRequest
            c.sessionId   = requesterSessionId;
            c.rfqId       = listId;
            return c;
        }

        /// T-0355: adds a line to this list.
        TestRfqCommand line(final long lineRfqId, final int lineInstrument, final int lineSide,
                            final long lineQuantity) {
            lines.add(quoteRequest(lineRfqId, sessionId, lineInstrument, lineSide, lineQuantity));
            return this;
        }

        static TestRfqCommand quoteRequest(final long rfqId, final int requesterSessionId,
                                           final int instrumentId, final int side, final long quantity) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 1; // QuoteRequest
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            c.instrumentId = instrumentId;
            c.side        = side;
            c.quantity    = quantity;
            return c;
        }

        static TestRfqCommand quote(final long rfqId, final int dealerSessionId, final long quoteId,
                                    final long bidPrice, final long askPrice, final long quantity,
                                    final int quoteType) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 2; // Quote
            c.sessionId   = dealerSessionId;
            c.rfqId       = rfqId;
            c.quoteId     = quoteId;
            c.bidPrice    = bidPrice;
            c.askPrice    = askPrice;
            c.quantity    = quantity;
            c.quoteType   = quoteType;
            return c;
        }

        static TestRfqCommand hitLift(final long rfqId, final int requesterSessionId, final long quoteId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 4; // QuoteResponse
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            c.quoteId     = quoteId;
            c.side        = 0; // QuoteRespType.HIT_LIFT (RfqEngine reads side as quoteRespType)
            return c;
        }

        /// T-0312: a hit naming the side the requester takes, FIX Side 1 (buy) or 2 (sell).
        static TestRfqCommand hitLift(final long rfqId, final int requesterSessionId, final long quoteId,
                                      final int fixSide) {
            TestRfqCommand c = hitLift(rfqId, requesterSessionId, quoteId);
            c.responseSide = fixSide;
            return c;
        }

        static TestRfqCommand requesterPass(final long rfqId, final int requesterSessionId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 4; // QuoteResponse
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            c.side        = 6; // QuoteRespType.PASS (T-0302: the engine's code for a pass)
            return c;
        }

        static TestRfqCommand requesterCancel(final long rfqId, final int requesterSessionId) {
            TestRfqCommand c = new TestRfqCommand();
            c.commandType = 3; // QuoteCancel
            c.sessionId   = requesterSessionId;
            c.rfqId       = rfqId;
            return c;
        }
    }

    /// Captured event from a `CapturingRfqEventPublisher` call.
    record CapturedEvent(
            String method,
            int targetSessionId,
            long rfqId,
            long quoteId,
            int instrumentId,
            int side,
            long price,
            long quantity,
            int status,
            String text,
            int counterpartyId) {

        /// An event naming no counterparty.
        CapturedEvent(final String methodArg, final int targetSessionIdArg, final long rfqIdArg, final long quoteIdArg,
                final int instrumentIdArg, final int sideArg, final long priceArg, final long quantityArg,
                final int statusArg, final String textArg) {
            this(methodArg, targetSessionIdArg, rfqIdArg, quoteIdArg, instrumentIdArg, sideArg, priceArg, quantityArg,
                    statusArg, textArg, 0);
        }
    }

    /// `RfqEventPublisher` that intercepts every published event and stores it
    /// in `.events()`. Bypasses the broken `transport.send(null)` path in
    /// the production publisher.
    static final class CapturingRfqEventPublisher extends RfqEventPublisher {

        private final List<CapturedEvent> events = new ArrayList<>();
        private int nesting;
        private IntPredicate awayDealer = target -> false;
        /// ADR 065: the engine's ids back to the test's; the identity without an engine.
        private TestIds ids = TestIds.identity();
        private java.util.function.IntUnaryOperator participantOfSession = session -> session;

        CapturingRfqEventPublisher() {
            super(new ListRfqEventJournal(), new AlwaysHeldLeaseManager());
        }

        /// ADR 065: maps the engine's ids back to the test's ([TestRfqEngine]).
        void ids(final TestIds idsArg) {
            this.ids = idsArg;
        }

        /// The target's session: the engine names a participant, the event goes to its live session.
        private int t(final int participant) {
            return participant != 0 ? targetOf(participant) : 0;
        }

        private long r(final long rfqId) {
            return ids.testRfq(rfqId);
        }

        private long q(final long quoteId) {
            return ids.testQuote(quoteId);
        }

        private long ref(final long requestRef) {
            return ids.testRef(requestRef);
        }

        private int cp(final int counterparty) {
            return ids.testParticipant(counterparty);
        }

        List<CapturedEvent> events() { return events; }

        /// The test's view of an event: kept once, by the outermost publish call (an overload the base class
        /// calls from another is not kept again).
        private void capture(final CapturedEvent event) {
            if (nesting == 0) {
                events.add(event);
            }
        }

        /// ADR 065 (T-0310): the event also goes to the journal as the base class writes it, so a replay of the
        /// command log can be checked against it ([RfqReplayExtension]).
        private void journal(final Runnable write) {
            nesting++;
            try {
                write.run();
            } finally {
                nesting--;
            }
        }

        @Override
        public void setAwayDealer(final IntPredicate awayDealerArg) {
            this.awayDealer = awayDealerArg;
            super.setAwayDealer(awayDealerArg);
        }

        /// Whether the engine has said `target` (a session, or a dealer id, as the test names it) is a dealer
        /// that is away.
        boolean isAwayDealer(final int target) {
            return awayDealer.test(participantOfSession.applyAsInt(target));
        }

        /// ADR 065: the participant a test's session is (the engine says away by participant).
        void participantOfSession(final java.util.function.IntUnaryOperator resolver) {
            this.participantOfSession = resolver;
        }

        List<CapturedEvent> eventsForSession(final int sessionId) {
            return events.stream().filter(e -> e.targetSessionId() == sessionId).toList();
        }

        List<CapturedEvent> eventsByMethod(final String method) {
            return events.stream().filter(e -> e.method().equals(method)).toList();
        }

        @Override
        public void publishRequestAccepted(final int requester, final long rfqId, final int instrumentId,
                final long expireTimeMs) {
            // T-0361: `price` carries when quoting closes, the acknowledgement's ExpireTime.
            capture(new CapturedEvent("RequestAccepted", t(requester), r(rfqId), 0,
                    instrumentId, 0, expireTimeMs, 0, 0,
                    ""));
            journal(() -> super.publishRequestAccepted(requester, rfqId, instrumentId, expireTimeMs));
        }

        @Override
        public void publishRequestRejected(final int requester, final long rfqId, final int instrumentId,
                final int reason, final @NonNull String text) {
            capture(new CapturedEvent("RequestRejected", t(requester), r(rfqId), 0, instrumentId, 0, 0, 0, reason,
                    text));
            journal(() -> super.publishRequestRejected(requester, rfqId, instrumentId, reason, text));
        }

        @Override
        public void publishRequestRejected(final int requester, final long rfqId, final int instrumentId,
                final int reason, final @NonNull String text, final int groupIndex, final int groupSize) {
            // T-0355: a line of a list refused as a whole; the group in `side` (index) and `quantity` (size).
            capture(new CapturedEvent("RequestRejectedGroup", t(requester), r(rfqId), 0, instrumentId, groupIndex, 0,
                    groupSize, reason, text));
            journal(() -> super.publishRequestRejected(requester, rfqId, instrumentId, reason, text, groupIndex,
                    groupSize));
        }

        @Override
        public void publishInvitation(final int dealer, final long rfqId, final int instrumentId, final int side,
                final long quantity, final long expireTimeMs, final int quoteType, final int groupIndex,
                final int groupSize, final int counterparty, final boolean sizeHidden) {
            // T-0312: an invitation hiding the size has " hidden" at the end of `text`.
            String hidden = sizeHidden ? " hidden" : "";
            if (groupSize == 0) {
                capture(new CapturedEvent("Invitation", t(dealer), r(rfqId), 0, instrumentId, side, 0, quantity,
                        quoteType, hidden.trim(), cp(counterparty)));
            } else {
                // T-0355: a dealer's invitation to a line of a WHOLE_LIST list; the group in `price` (index) and
                // `text` ("g=index/size").
                capture(new CapturedEvent("InvitationGroup", t(dealer), r(rfqId), 0, instrumentId, side, groupIndex,
                        quantity, quoteType, "g=" + groupIndex + "/" + groupSize + hidden, cp(counterparty)));
            }
            journal(() -> super.publishInvitation(dealer, rfqId, instrumentId, side, quantity, expireTimeMs,
                    quoteType, groupIndex, groupSize, counterparty, sizeHidden));
        }

        @Override
        public void publishInvitation(final int dealer, final long rfqId, final int instrumentId, final int side,
                final long quantity, final long expireTimeMs, final int quoteType) {
            // T-0342: the requested QuoteType in the status slot.
            capture(new CapturedEvent("Invitation", t(dealer), r(rfqId), 0,
                    instrumentId, side, 0, quantity, quoteType,
                    ""));
            journal(() -> super.publishInvitation(dealer, rfqId, instrumentId, side, quantity, expireTimeMs,
                    quoteType));
        }

        @Override
        public void publishQuoteStatusUpdate(final int targetSessionId, final long rfqId,
                final long quoteId, final int quoteStatus, final @Nullable String text) {
            capture(new CapturedEvent("QuoteStatusUpdate", t(targetSessionId), r(rfqId), q(quoteId),
                    0, 0, 0, 0, quoteStatus, text == null ? "" : text));
            journal(() -> super.publishQuoteStatusUpdate(targetSessionId, rfqId, quoteId, quoteStatus, text));
        }

        @Override
        public void publishQuoteReject(final int targetSessionId, final long rfqId, final @NonNull String text) {
            capture(new CapturedEvent("QuoteReject", t(targetSessionId), r(rfqId), q(0),
                    0, 0, 0, 0, 5, text));
            journal(() -> super.publishQuoteReject(targetSessionId, rfqId, text));
        }

        @Override
        public void publishQuotePresented(final int requester, final long rfqId, final long quoteId,
                final int instrumentId, final long bid, final long offer, final long bidSize, final long offerSize,
                final int quoteType, final long validUntilMs, final int counterparty, final long responseRef) {
            // T-0357: a re-quote answering a counter has " ref=<the counter's reference>" after the offer.
            // T-0358: every overload reaches this one; `quantity` is the larger side's size.
            capture(new CapturedEvent("QuotePresented", t(requester), r(rfqId), q(quoteId),
                    instrumentId, 0, bid, Math.max(bidSize, offerSize), quoteType,
                    "offer=" + offer + (responseRef != 0 ? " ref=" + ref(responseRef) : ""), cp(counterparty)));
            journal(() -> super.publishQuotePresented(requester, rfqId, quoteId, instrumentId, bid, offer, bidSize,
                    offerSize, quoteType, validUntilMs, counterparty, responseRef));
        }

        @Override
        public void publishCounter(final int dealer, final long rfqId, final long quoteId, final int instrumentId,
                final int side, final long price, final long offer, final long quantity) {
            // T-0357: the counter passed on; its offer in `text` ("offer=<offer>").
            capture(new CapturedEvent("Counter", t(dealer), r(rfqId), q(quoteId),
                    instrumentId, side, price, quantity, 2,
                    "offer=" + offer));
            journal(() -> super.publishCounter(dealer, rfqId, quoteId, instrumentId, side, price, offer, quantity));
        }

        @Override
        public void publishCounterStatus(final int targetSessionId, final long rfqId, final long quoteId,
                final int quoteStatus, final String text, final long responseRef) {
            // T-0357: a report about a counter; the counter's reference in `quantity`.
            capture(new CapturedEvent("CounterStatus", t(targetSessionId), r(rfqId), q(quoteId),
                    0, 0, 0, ref(responseRef),
                    quoteStatus, text));
            journal(() -> super.publishCounterStatus(targetSessionId, rfqId, quoteId, quoteStatus, text, responseRef));
        }

        @Override
        public void publishTradeExecuted(final int targetSessionId, final long rfqId, final long quoteId,
                final int instrumentId, final int side, final long price, final long quantity,
                final long responseRef, final long tradeId, final int accountId, final int counterparty,
                final long checkId, final NotionalBasis basis) {
            capture(new CapturedEvent("TradeExecuted", t(targetSessionId), r(rfqId), q(quoteId),
                    instrumentId, side, price, quantity, 0, null, cp(counterparty)));
            journal(() -> super.publishTradeExecuted(targetSessionId, rfqId, quoteId, instrumentId, side, price,
                    quantity, responseRef, tradeId, accountId, counterparty, checkId, basis));
        }

        @Override
        public void publishRfqEnded(final int requester, final long rfqId, final int quoteStatus,
                final @NonNull String text) {
            capture(new CapturedEvent("RfqEnded", t(requester), r(rfqId), 0, 0, 0, 0, 0, quoteStatus, text));
            journal(() -> super.publishRfqEnded(requester, rfqId, quoteStatus, text));
        }

        @Override
        public void publishDealerRfqEnded(final int dealer, final long rfqId, final int instrumentId,
                final int quoteStatus, final @NonNull String text) {
            capture(new CapturedEvent("DealerRfqEnded", t(dealer), r(rfqId), 0, instrumentId, 0, 0, 0, quoteStatus,
                    text));
            journal(() -> super.publishDealerRfqEnded(dealer, rfqId, instrumentId, quoteStatus, text));
        }

        @Override
        public void publishQuoteExpired(final int targetSessionId, final long rfqId, final long quoteId) {
            capture(new CapturedEvent("QuoteExpired", t(targetSessionId), r(rfqId), q(quoteId),
                    0, 0, 0, 0, 7, ""));
            journal(() -> super.publishQuoteExpired(targetSessionId, rfqId, quoteId));
        }

        @Override
        public void publishDealerNotice(final int dealer, final long rfqId, final long quoteId,
                final int instrumentId, final int quoteRespType, final long bid, final long offer,
                final @NonNull String text, final int tradedSide) {
            // T-0312: the side the requester traded in `side`.
            capture(new CapturedEvent("DealerNotice", t(dealer), r(rfqId), q(quoteId),
                    instrumentId, tradedSide, bid, offer,
                    quoteRespType, text));
            journal(() -> super.publishDealerNotice(dealer, rfqId, quoteId, instrumentId, quoteRespType, bid, offer,
                    text, tradedSide));
        }

        @Override
        public void publishStatusReport(final int targetSessionId, final long rfqId, final long quoteId,
                final int instrumentId, final int quoteStatus, final long bid, final long offer, final long bidSize,
                final long offerSize, final long expireTimeMs, final String text, final long requestRef,
                final int counterparty, final long counterPrice, final int counterSide) {
            // T-0363: text is "ref=<ref>", then " <reason>" and " @<when quoting closes>" when given; T-0357:
            // then " counter=<price>" when the answer carries a counter's price; T-0312: the counter's side in
            // `side`. T-0358: every overload reaches this one; `quantity` is the larger side's size.
            capture(new CapturedEvent("StatusReport", t(targetSessionId), r(rfqId), q(quoteId),
                    instrumentId, counterSide,
                    bid, Math.max(bidSize, offerSize), quoteStatus, "ref=" + ref(requestRef)
                            + (text.isEmpty() ? "" : " " + text)
                            + (expireTimeMs > 0 ? " @" + expireTimeMs : "")
                            + (counterPrice != 0 ? " counter=" + counterPrice : ""), cp(counterparty)));
            journal(() -> super.publishStatusReport(targetSessionId, rfqId, quoteId, instrumentId, quoteStatus, bid,
                    offer, bidSize, offerSize, expireTimeMs, text, requestRef, counterparty, counterPrice,
                    counterSide));
        }

        @Override
        public void publishResponseRejected(final int requester, final long rfqId, final long quoteId,
                final int instrumentId, final int side, final @NonNull String text, final long responseRef) {
            capture(new CapturedEvent("ResponseRejected", t(requester), r(rfqId), q(quoteId), instrumentId, side, 0,
                    ref(responseRef), 8, text));
            journal(() -> super.publishResponseRejected(requester, rfqId, quoteId, instrumentId, side, text,
                    responseRef));
        }

        @Override
        public void publishWithdrawalsDone(final int dealer) {
            capture(new CapturedEvent("WithdrawalsDone", t(dealer), 0, 0, 0, 0, 0, 0, 0, ""));
            journal(() -> super.publishWithdrawalsDone(dealer));
        }
    }

    /// T-0303: a transport that keeps the timer commands sent to it.
    static final class CapturingTransport implements Transport<RfqCommand, RfqEvent> {
        private final List<RfqCommand> sent = new ArrayList<>();

        List<RfqCommand> sent() { return sent; }

        @Override public boolean send(final RfqCommand command) { sent.add(command); return true; }
        @Override public RfqEvent poll() { return null; }
        @Override public int drain(final @NonNull Consumer<RfqEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    /// No-op transport for tests; never enqueues anything.
    static final class NoopTransport implements Transport<RfqCommand, RfqEvent> {
        @Override public boolean send(final RfqCommand command) { return true; }
        @Override public RfqEvent poll() { return null; }
        @Override public int drain(final @NonNull Consumer<RfqEvent> handler, final int limit) { return 0; }
        @Override public void close() {}
    }

    /// Always-held lease manager so `RfqEventPublisher.publish` would not short-circuit.
    static final class AlwaysHeldLeaseManager implements LeaseManager {
        @Override public long tryAcquire() { return 1L; }
        @Override public void heartbeat(final long fencingToken) {}
        @Override public void release(final long fencingToken) {}
        @Override public boolean isHeld() { return true; }
        @Override public long currentFencingToken() { return 1L; }
    }

    /// T-0361: a dealer policy open to every dealer ([DealerPolicy#OPEN]) whose quote life is the venue's,
    /// or an instrument's own where one is set.
    static final class QuoteLifePolicy implements DealerPolicy {
        private final Map<Integer, RfqQuoteLife> byInstrument =
                new HashMap<>();
        private RfqQuoteLife venue;

        QuoteLifePolicy(final RfqQuoteLife venueArg) {
            this.venue = venueArg;
        }

        /// Sets the venue's quote life.
        QuoteLifePolicy venue(final RfqQuoteLife life) {
            this.venue = life;
            return this;
        }

        /// Sets an instrument's own quote life.
        QuoteLifePolicy instrument(final int instrumentId, final RfqQuoteLife life) {
            byInstrument.put(instrumentId, life);
            return this;
        }

        @Override public RfqQuoteLife quoteLife(final int instrumentId) {
            return byInstrument.getOrDefault(instrumentId, venue);
        }
        @Override public int firmOf(final int dealerId) { return OPEN.firmOf(dealerId); }
        @Override public boolean isDealerFirm(final int firmId) { return OPEN.isDealerFirm(firmId); }
        @Override public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
            return OPEN.mayAsk(requesterFirmId, dealerFirmId);
        }
        @Override public int minDealers(final int instrumentId) { return OPEN.minDealers(instrumentId); }
        @Override public int maxDealers(final int instrumentId) { return OPEN.maxDealers(instrumentId); }
        @Override public boolean singleDealerWindow(final int instrumentId) {
            return OPEN.singleDealerWindow(instrumentId);
        }
    }


    /// ADR 065 (T-0310): the settings a test's run starts with: the engines' construction values in the tests.
    ///
    /// @param restartMode END or REBUILD
    /// @return the settings
    static RfqRunSettings settings(final int restartMode) {
        return new RfqRunSettings(restartMode, 4, 8, 0, 16, 120L, 0L, 120_000L, 0, 0, 2_000L, false, true, 0, 0,
                false, 1, 1, RfqRunSettings.SELECTION_BEST_PRICE, 0d, 0d, false, false, 0, -1, Long.MAX_VALUE, false,
                RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE);
    }

    /// ADR 065: a logged command.
    ///
    /// @param seqNo its number
    /// @param timestampMs its logged time
    /// @param command the command
    record LoggedCommand(long seqNo, long timestampMs, RfqCommand command) { }

    /// ADR 065: a command log kept in a list, which a start replays ([RfqCommandSource]). Each command is
    /// kept as the venue's log keeps it: encoded with the log's codec and decoded again, so a test that changes
    /// a command after sending it does not change what was logged, and a field the codec drops shows in the
    /// replay.
    static final class RecordingCommandLog implements RfqCommandRecorder, RfqCommandSource {
        final List<LoggedCommand> entries = new ArrayList<>();
        long last;
        private final RfqCommandCodec codec = new RfqCommandCodec();

        @Override
        public void append(final long seqNo, final long timestampMs, final RfqCommand command) {
            UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqCommandCodec.length(command)]);
            int length = codec.encode(command, seqNo, timestampMs, buffer, 0);
            entries.add(new LoggedCommand(seqNo, timestampMs, codec.decode(buffer, 0, length)));
        }

        @Override
        public long lastSeqNo() {
            return entries.isEmpty() ? last : entries.get(entries.size() - 1).seqNo();
        }

        @Override
        public void forEach(final RfqCommandSource.Entry entry) {
            for (final LoggedCommand logged : List.copyOf(entries)) {
                entry.accept(logged.seqNo(), logged.timestampMs(), logged.command());
            }
        }
    }
}
