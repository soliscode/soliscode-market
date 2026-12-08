/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;

import org.jspecify.annotations.Nullable;

import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.QuoteWindowStrategy;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.FirstResponseStrategy;
import com.soliscode.market.rfq.strategy.MinDealerWindowStrategy;
import com.soliscode.market.rfq.strategy.RequesterControlledStrategy;

/// ADR 065 (T-0310): the engine as the tests written before ADR 065 drive it, with the test playing the
/// gateway. For each [TestRfqCommand] it:
///
/// - logs on, before its first command, each session the test names (`SESSION_UP`, CompID `P<participant>`
///   when the command names a participant, else `S<session>`; a dealer's own session is the dealer id the
///   test gives), with its firm from the test's [DealerPolicy];
/// - resolves the facts a QuoteRequest opens under from the test's [DealerRouter], [DealerPolicy], SEALED
///   predicate and window strategy, and carries them in the entry, logging on (or, while the engine tracks
///   dealer sessions, only numbering) the dealers the instrument lists;
/// - sends the command with the ids the engine gave in place of the test's ([TestIds]), and keeps the ids
///   the engine gives it.
///
/// The [RfqEngineTestSupport.CapturingRfqEventPublisher] maps the events back to the test's ids.
class TestRfqEngine extends RfqEngine {

    private final QuoteWindowStrategy window;
    private final DealerRouter router;
    private final VenueClock testClock;
    private final RfqTimerCommandPublisher timerPublisher;
    private final TestIds ids = new TestIds();
    private DealerPolicy policy = DealerPolicy.OPEN;
    private IntPredicate sealed = instrumentId -> false;
    private boolean tracking;
    /// The CompID each session (or dealer id) is logged on under; the sessions logged on now.
    private final Map<Integer, String> compIdOf = new HashMap<>();
    private final Set<Integer> loggedOn = new LinkedHashSet<>();
    private long probe = -1_000L;
    private final Set<Integer> listedDealers = new LinkedHashSet<>();
    private final Map<Integer, Integer> declared = new HashMap<>();
    /// ADR 065 (section 6): the test's "gateway": its risk check, whether it answers on its own, the checks
    /// asked and not answered (from the journal), and how deep the test's commands are nested.
    private @Nullable RfqRiskCheck risk;
    private boolean autoAnswer = true;
    private final List<RfqEvent> asked = new ArrayList<>();
    private int depth;
    /// ADR 065 (box 1): this engine's run under [RfqReplayExtension], `null` outside it; whether it is starting.
    private final RfqReplayCheck.@Nullable Run replayRun;
    private boolean starting;

    TestRfqEngine(final RfqProcessorPool pool, final RfqCommandConsumer consumer, final RfqEventPublisher publisher,
                  final QuoteWindowStrategy windowArg, final QuoteSelectionStrategy selection,
                  final DealerRouter routerArg, final RfqTradeReporter reporter, final @Nullable RfqLeaseHolder lease,
                  final RfqTimerCommandPublisher timers, final QuoteTypeEnforcer enforcer, final int maxRfqs,
                  final boolean allowUpdate, final boolean allowNegotiation, final int quantityPolicy,
                  final int executionMode, final int selectionTimeoutSeconds, final int negotiationTimeoutSeconds,
                  final long maxTimerSeconds) {
        this(pool, consumer, publisher, windowArg, selection, routerArg, reporter, lease, timers, enforcer, maxRfqs,
            allowUpdate, allowNegotiation, quantityPolicy, executionMode, selectionTimeoutSeconds,
            negotiationTimeoutSeconds, maxTimerSeconds, VenueClock.SYSTEM);
    }

    TestRfqEngine(final RfqProcessorPool pool, final RfqCommandConsumer consumer, final RfqEventPublisher publisher,
                  final QuoteWindowStrategy windowArg, final QuoteSelectionStrategy selection,
                  final DealerRouter routerArg, final RfqTradeReporter reporter, final @Nullable RfqLeaseHolder lease,
                  final RfqTimerCommandPublisher timers, final QuoteTypeEnforcer enforcer, final int maxRfqs,
                  final boolean allowUpdate, final boolean allowNegotiation, final int quantityPolicy,
                  final int executionMode, final int selectionTimeoutSeconds, final int negotiationTimeoutSeconds,
                  final long maxTimerSeconds, final VenueClock clock) {
        super(pool, consumer, publisher, selection, reporter, lease, timers, enforcer, maxRfqs, allowUpdate,
            allowNegotiation, quantityPolicy, executionMode, selectionTimeoutSeconds, negotiationTimeoutSeconds,
            maxTimerSeconds, clock);
        this.window = windowArg;
        this.router = routerArg;
        this.testClock = clock;
        this.timerPublisher = timers;
        // ADR 065 (box 1): under [RfqReplayExtension], the engine logs its commands and is replayed after the test.
        this.replayRun = RfqReplayCheck.register(this, publisher.journal(), RfqReplayCheck.EngineArgs.of(pool,
            enforcer, selection, maxRfqs, allowUpdate, allowNegotiation, quantityPolicy, executionMode,
            selectionTimeoutSeconds, negotiationTimeoutSeconds, maxTimerSeconds));
        if (replayRun != null) {
            setCommandLog(new RfqEngineTestSupport.RecordingCommandLog());
        }
        if (publisher instanceof RfqEngineTestSupport.CapturingRfqEventPublisher capturing) {
            capturing.ids(ids);
            capturing.participantOfSession(session -> {
                String compId = compIdOf.get(session);
                return compId != null ? participantNumber(compId) : 0;
            });
        }
        if (publisher.journal() instanceof ListRfqEventJournal list) {
            list.ids(ids);
            list.onAppend(e -> {
                if (e.eventType() == RfqEvent.RISK_CHECK) {
                    asked.add(e);
                }
            });
        }
    }

    /// The engine's timer publisher.
    RfqTimerCommandPublisher timerPublisher() {
        return timerPublisher;
    }

    /// The test's ids and the engine's.
    TestIds ids() {
        return ids;
    }

    /// ADR 065: this engine starts where `previous` stopped (the same journal and command log): the test's ids
    /// and CompIDs go on; no session is logged on (the start clears them).
    void continueFrom(final TestRfqEngine previous) {
        ids.copyFrom(previous.ids);
        compIdOf.putAll(previous.compIdOf);
        listedDealers.addAll(previous.listedDealers);
        loggedOn.clear();
    }

    @Override
    public void start(final RfqCommandSource log, final com.soliscode.market.api.RfqEventReader journal,
                      final RfqEventComparator comparator, final com.soliscode.market.api.RfqRunSettings settings) {
        loggedOn.clear();
        RfqReplayCheck.Run run = replayRun;
        if (run != null) {
            run.starting();
        }
        starting = true;
        try {
            super.start(log, journal, comparator, settings);
        } finally {
            starting = false;
        }
    }

    // --- ADR 065 (box 1): what the replay check must know ---------------------------------------------------

    @Override
    public void setCommandLog(final com.soliscode.market.api.RfqCommandLog logArg) {
        super.setCommandLog(logArg);
        RfqReplayCheck.Run run = replayRun;
        if (run != null) {
            run.log(logArg instanceof RfqEngineTestSupport.RecordingCommandLog recording ? recording : null);
        }
    }

    /// A setting the test gives the engine (not one the engine sets itself, from a start command), kept for its
    /// twin at the same place in the log.
    private void setting(final java.util.function.Consumer<RfqEngine> apply) {
        RfqReplayCheck.Run run = replayRun;
        if (run != null && depth == 0 && !starting) {
            run.setting(lastSeqNo(), apply);
        }
    }

    @Override
    void setWithdrawOnDealerLimit(final boolean withdraw) {
        super.setWithdrawOnDealerLimit(withdraw);
        setting(e -> e.setWithdrawOnDealerLimit(withdraw));
    }

    @Override
    void setMaxConcurrentRfqsPerRequesterInstrument(final int limit) {
        super.setMaxConcurrentRfqsPerRequesterInstrument(limit);
        setting(e -> e.setMaxConcurrentRfqsPerRequesterInstrument(limit));
    }

    @Override
    void setRememberedRfqs(final long count) {
        super.setRememberedRfqs(count);
        setting(e -> e.setRememberedRfqs(count));
    }

    @Override
    void setAllowDealerQuoteUpdate(final boolean allow) {
        super.setAllowDealerQuoteUpdate(allow);
        setting(e -> e.setAllowDealerQuoteUpdate(allow));
    }

    @Override
    void setListSettings(final RfqListSettings settings) {
        super.setListSettings(settings);
        setting(e -> e.setListSettings(settings));
    }

    @Override
    void setMinWindowSeconds(final long seconds) {
        super.setMinWindowSeconds(seconds);
        setting(e -> e.setMinWindowSeconds(seconds));
    }

    @Override
    void configureBestExecution(final int maxQuotes, final String selectionStrategy) {
        super.configureBestExecution(maxQuotes, selectionStrategy);
        setting(e -> e.configureBestExecution(maxQuotes, selectionStrategy));
    }

    /// T-0311: the test's dealer policy: the facts the "gateway" resolves for each request.
    void setDealerPolicy(final DealerPolicy policyArg) {
        this.policy = policyArg;
    }

    /// T-0303: which instruments the "gateway" resolves as SEALED.
    void setSealedPresentation(final IntPredicate sealedArg) {
        this.sealed = sealedArg;
    }

    /// T-0308, ADR 065 (section 6): the test's risk check, keyed by the sessions the test names. The test plays
    /// the requester's gateway: it reads each `RISK_CHECK` the engine journals, checks both legs with it (every
    /// trade passes without one), counts a passed trade in flight under its check id, and sends the answer
    /// after the command; unless the test answers itself ([#autoAnswer]).
    ///
    /// @param check the test's risk check
    /// @param withdraw whether a refusal for the dealer's limits withdraws the quote
    void setRiskCheck(final RfqRiskCheck check, final boolean withdraw) {
        this.risk = check;
        setWithdrawOnDealerLimit(withdraw);
    }

    /// ADR 065: whether the test's "gateway" answers each check after the command (the default) or leaves it
    /// to the test ([#asked], [#answer]).
    void autoAnswer(final boolean on) {
        this.autoAnswer = on;
    }

    /// ADR 065: the checks the engine asked and the test has not answered, in the order asked.
    List<RfqEvent> asked() {
        return List.copyOf(asked);
    }

    /// ADR 065: the test answers a check (the "gateway"'s `RISK_ANSWER`).
    void answer(final long checkId, final int verdict, final String text, final int scopeKind, final int scopeId) {
        asked.removeIf(e -> e.checkId() == checkId);
        onCommand(TestRfqCommand.riskAnswer(checkId, verdict, text, scopeKind, scopeId));
    }

    /// ADR 065: the test passes a check.
    void pass(final long checkId) {
        answer(checkId, RfqCommand.RISK_PASS, "", RfqCommand.BLOCKED_SCOPE_NONE, 0);
    }

    /// After each command the test sent: the checks it asked answered by the test's risk check.
    private void gateway() {
        while (autoAnswer && !asked.isEmpty()) {
            RfqEvent check = asked.remove(0);
            answerByRisk(check);
            }
    }

    private void answerByRisk(final RfqEvent e) {
        RfqRiskCheck check = risk;
        int verdict = RfqCommand.RISK_PASS;
        String text = "";
        if (check != null) {
            verdict = check.check(e.instrumentId(), sessionOfParticipant(e.participantId()), e.firmId(),
                e.accountId(), e.side(), sessionOfParticipant(e.counterpartyId()), e.counterpartyAccountId(),
                e.price(), e.quantity());
            text = check.refusal();
            if (verdict == RfqCommand.RISK_PASS) {
                check.executing(e.checkId(), e.instrumentId(), e.accountId(), e.side(), e.counterpartyAccountId(),
                    e.price(), e.quantity());
            }
        }
        boolean blocked = verdict == RfqCommand.RISK_DEALER_BLOCKED;
        depth++;
        try {
            super.onCommand(TestRfqCommand.riskAnswer(e.checkId(), verdict, text,
                blocked ? RfqCommand.BLOCKED_SCOPE_PARTICIPANT : RfqCommand.BLOCKED_SCOPE_NONE,
                blocked ? e.counterpartyId() : 0));
        } finally {
            depth--;
        }
    }

    /// The session (or dealer id) the test logged a participant on under; its number when none.
    private int sessionOfParticipant(final int participant) {
        for (final Map.Entry<Integer, String> e : compIdOf.entrySet()) {
            if (participantNumber(e.getValue()) == participant) {
                return e.getKey();
            }
        }
        return participant;
    }

    @Override
    void setTrackDealerSessions(final boolean track) {
        this.tracking = track;
        super.setTrackDealerSessions(track);
        setting(e -> e.setTrackDealerSessions(track));
    }

    /// The highest RFQ id given, as the test named it.
    @Override
    long latestRfqId() {
        return ids.testRfq(super.latestRfqId());
    }

    @Override
    @Nullable RfqProcessor processorOf(final long rfqId) {
        return super.processorOf(ids.venueRfq(rfqId));
    }

    @Override
    void onCommand(final RfqCommand command) {
        depth++;
        try {
            translate(command);
        } finally {
            depth--;
        }
        if (depth == 0) {
            gateway();
        }
    }

    private void translate(final RfqCommand command) {
        if (!(command instanceof TestRfqCommand test) || test.commandType == 14) {
            super.onCommand(command); // the timers', the start's and risk answers carry the engine's ids
            return;
        }
        switch (test.commandType) {
            case 7, 8 -> session(test);
            case 1 -> request(test);
            default -> sendTranslated(test);
        }
    }

    // --- sessions ---------------------------------------------------------------------------------------

    private String compIdFor(final int session, final int participant) {
        int named = participant != 0 ? participant : declared.getOrDefault(session, 0);
        return named != 0 ? "P" + named : "S" + session;
    }

    /// The participant behind a session (or a dealer id) the test names, from its first logon: as the test
    /// once named it on its commands (ADR 065: the logon names it now).
    void declare(final int session, final int participant) {
        declared.put(session, participant);
    }

    private void session(final TestRfqCommand test) {
        boolean dealer = test.dealerId != 0;
        int session = dealer ? test.dealerId : test.sessionId;
        if (test.commandType == 8) {
            logon(session, compIdFor(session, test.participantId), dealer || isListedDealer(session));
            return;
        }
        if (!loggedOn.contains(session)) {
            logon(session, compIdFor(session, test.participantId), dealer);
        }
        TestRfqCommand down = copy(test);
        down.sessionId = session;
        down.dealerId = 0;
        down.participantId = 0;
        super.onCommand(down);
        loggedOn.remove(session);
    }

    private void logon(final int session, final String compId, final boolean deals) {
        compIdOf.put(session, compId);
        loggedOn.add(session);
        TestRfqCommand up = new TestRfqCommand();
        up.commandType = 8;
        up.sessionId = session;
        up.compId = compId;
        up.firmDeals = deals;
        up.firmId = policy.firmOf(session);
        super.onCommand(up);
        int number = participantNumber(compId);
        ids.participant(number, compId.startsWith("P") ? Integer.parseInt(compId.substring(1)) : 0);
    }

    /// A dealer the instrument lists, numbered so that the list can name it: logged on, or, while the engine
    /// tracks dealer sessions (only those logged on are invited), logged on and off again.
    private void numberDealer(final int dealer) {
        if (compIdOf.containsKey(dealer)) {
            return;
        }
        logon(dealer, compIdFor(dealer, 0), true);
        if (tracking) {
            TestRfqCommand down = new TestRfqCommand();
            down.commandType = 7;
            down.sessionId = dealer;
            super.onCommand(down);
            loggedOn.remove(dealer);
        }
    }

    private boolean isListedDealer(final int session) {
        return listedDealers.contains(session);
    }

    private void ensureSession(final TestRfqCommand test) {
        int session = test.sessionId;
        if (session != 0 && !loggedOn.contains(session)) {
            String compId = compIdOf.containsKey(session) && test.participantId == 0 ? compIdOf.get(session)
                : compIdFor(session, test.participantId);
            if (test.commandType == 1 && test.dealerId != 0) {
                // A requester that may also quote: one participant, the dealer's.
                compId = compIdOf.getOrDefault(test.dealerId, "S" + test.dealerId);
            }
            logon(session, compId, test.commandType != 1 || isListedDealer(session));
        }
    }

    // --- requests ---------------------------------------------------------------------------------------

    private void request(final TestRfqCommand test) {
        List<TestRfqCommand> lines = test.lines.isEmpty() ? List.of(test) : test.lines;
        for (final TestRfqCommand line : lines) {
            int[] dealers = router.resolveEligibleDealers(line.instrumentId);
            if (!DealerRouter.isNoDealerList(dealers) && !DealerRouter.isEveryDealer(dealers)) {
                for (final int dealer : dealers) {
                    listedDealers.add(dealer);
                    numberDealer(dealer);
                }
            }
        }
        ensureSession(test);
        TestRfqCommand sent = copy(test);
        sent.rfqId = 0;
        sent.participantId = 0;
        sent.dealerId = 0;
        sent.terms = terms(test.instrumentId, test);
        List<TestRfqCommand> sentLines = new ArrayList<>();
        for (final TestRfqCommand line : test.lines) {
            TestRfqCommand l = copy(line);
            l.terms = terms(line.instrumentId, test);
            sentLines.add(l);
        }
        sent.lines = sentLines;
        dealerFirmFacts(sent, test);
        // The ids the engine will give, known before its events are captured.
        long before = super.latestRfqId();
        ids.rfq(test.rfqId, before + 1);
        for (int i = 0; i < test.lines.size(); i++) {
            ids.rfq(test.lines.get(i).rfqId, before + 2 + i);
        }
        super.onCommand(sent);
    }

    /// The facts of the instrument, as the test's policy, SEALED predicate, window strategy and router give them.
    private RfqInstrumentTerms terms(final int instrumentId, final TestRfqCommand request) {
        int[] dealers = router.resolveEligibleDealers(instrumentId);
        int kind;
        List<String> compIds = new ArrayList<>();
        if (DealerRouter.isNoDealerList(dealers)) {
            kind = RfqInstrumentTerms.NO_LIST;
        } else if (DealerRouter.isEveryDealer(dealers)) {
            kind = RfqInstrumentTerms.EVERY_DEALER;
        } else {
            kind = RfqInstrumentTerms.LISTED;
            for (final int dealer : dealers) {
                compIds.add(compIdOf.getOrDefault(dealer, "S" + dealer));
            }
        }
        RfqWindowType type = RfqWindowType.TIMER;
        int minDealers = 1;
        long probeId = probe--;
        long deadline = window.onRfqOpened(probeId, instrumentId, 0L);
        if (window instanceof MinDealerWindowStrategy) {
            type = RfqWindowType.MIN_DEALER;
            while (minDealers < 64 && !window.onQuoteReceived(probeId, minDealers)) {
                minDealers++;
            }
        } else if (window instanceof FirstResponseStrategy) {
            type = RfqWindowType.FIRST_RESPONSE;
        } else if (window instanceof RequesterControlledStrategy) {
            type = RfqWindowType.REQUESTER_CLOSE;
        }
        window.onRfqClosed(probeId);
        long duration = deadline == Long.MAX_VALUE ? 0L : Math.max(1L, deadline - testClock.millis());
        return new RfqInstrumentTerms(policy.disclosure(instrumentId), policy.dealerFeedback(instrumentId),
            policy.showsSize(instrumentId), policy.minQuoteSize(instrumentId), policy.quoteLife(instrumentId),
            policy.maxDealers(instrumentId), policy.minDealers(instrumentId), policy.anonymousMinDealers(instrumentId),
            policy.singleDealerWindow(instrumentId), sealed.test(instrumentId), type, duration, minDealers, kind,
            compIds);
    }

    /// The facts of each dealer firm the request names or the instruments' dealers belong to, and of each
    /// firm of a dealer logged on, as the test's policy gives them for the requester's firm.
    private void dealerFirmFacts(final TestRfqCommand sent, final TestRfqCommand test) {
        Set<Integer> firms = new LinkedHashSet<>();
        for (final int firm : test.namedDealers) {
            firms.add(firm);
        }
        for (final TestRfqCommand line : test.lines) {
            for (final int firm : line.namedDealers) {
                firms.add(firm);
            }
        }
        for (final int session : compIdOf.keySet()) {
            firms.add(policy.firmOf(session));
        }
        sent.dealerFirms.clear();
        for (final int firm : firms) {
            sent.dealerFirms.add(new int[] {firm, policy.isDealerFirm(firm) ? 1 : 0,
                policy.mayAsk(test.firmId, firm) ? 1 : 0});
        }
    }

    // --- everything else --------------------------------------------------------------------------------

    private void sendTranslated(final TestRfqCommand command) {
        TestRfqCommand test = command;
        if (test.commandType == 10 && test.dealerId != 0) {
            // A status request as a dealer: the dealer's own session.
            test = copy(command);
            test.sessionId = command.dealerId;
        }
        ensureSession(test);
        TestRfqCommand sent = copy(test);
        sent.rfqId = ids.venueRfq(test.rfqId);
        sent.participantId = 0;
        sent.dealerId = 0;
        if (test.commandType != 5 || test.timerType == 2 || test.timerType == 4) {
            sent.quoteId = test.commandType == 2 ? 0 : ids.venueQuote(test.quoteId);
        }
        List<TestRfqCommand> sentLines = new ArrayList<>();
        for (final TestRfqCommand line : test.lines) {
            TestRfqCommand l = copy(line);
            l.rfqId = ids.venueRfq(line.rfqId);
            sentLines.add(l);
        }
        sent.lines = sentLines;
        // The ids the engine will give, known before its events are captured.
        if (test.commandType == 2) {
            ids.quote(test.quoteId, latestQuoteId() + 1);
        }
        if (test.commandType == 4 || test.commandType == 10) {
            ids.ref(test.requestRef, latestResponseRef() + 1);
        }
        super.onCommand(sent);
    }

    static TestRfqCommand copy(final TestRfqCommand c) {
        TestRfqCommand d = new TestRfqCommand();
        d.commandType = c.commandType;
        d.sessionId = c.sessionId;
        d.side = c.side;
        d.timerType = c.timerType;
        d.quoteType = c.quoteType;
        d.rfqId = c.rfqId;
        d.quoteId = c.quoteId;
        d.instrumentId = c.instrumentId;
        d.bidPrice = c.bidPrice;
        d.askPrice = c.askPrice;
        d.bidQuantity = c.bidQuantity;
        d.askQuantity = c.askQuantity;
        d.quantity = c.quantity;
        d.expireTimeMs = c.expireTimeMs;
        d.dealerId = c.dealerId;
        d.requestRef = c.requestRef;
        d.participantId = c.participantId;
        d.firmId = c.firmId;
        d.accountId = c.accountId;
        d.responseSide = c.responseSide;
        d.namedDealers = c.namedDealers.clone();
        d.lineNumber = c.lineNumber;
        d.lines = new ArrayList<>(c.lines);
        d.clientId = c.clientId;
        d.quoteClientId = c.quoteClientId;
        d.compId = c.compId;
        d.firmDeals = c.firmDeals;
        d.terms = c.terms;
        d.dealerFirms = new ArrayList<>(c.dealerFirms);
        d.runSettings = c.runSettings;
        d.checkId = c.checkId;
        d.riskVerdict = c.riskVerdict;
        d.riskText = c.riskText;
        d.blockedScopeKind = c.blockedScopeKind;
        d.blockedScopeId = c.blockedScopeId;
        return d;
    }
}
