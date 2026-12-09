/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqInstrumentTerms;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.RecordingCommandLog;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310, section 6): the engine as the gateway drives it, with the test answering its risk checks.
/// Dealers A, B and C log on first (participants 1, 2 and 3; A and C of firm 10, B of firm 20), then the
/// requester (participant 4, firm 30). RFQ ids, quote ids and check ids are the engine's.
final class RiskFixture {

    static final long START = 1_800_000_000_000L;
    static final int INSTRUMENT = 100;
    static final int REQUESTER = 1;
    static final int DEALER_A = 2;
    static final int DEALER_B = 3;
    static final int DEALER_C = 4;
    /// Participant numbers, in logon order.
    static final int P_A = 1;
    static final int P_B = 2;
    static final int P_C = 3;
    static final int P_REQUESTER = 4;
    static final int FIRM_AC = 10;
    static final int FIRM_B = 20;
    static final int FIRM_REQUESTER = 30;
    static final int REQUESTER_ACCOUNT = 5;
    static final long QTY = 100L;
    static final long WINDOW_MS = 30_000L;

    final AtomicLong now = new AtomicLong(START);
    final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    final ListRfqEventJournal journal = new ListRfqEventJournal();
    final RecordingCommandLog log = new RecordingCommandLog();
    final CapturingTransport timers = new CapturingTransport();
    final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    final int executionMode;
    RfqEngine engine;

    RiskFixture(final int executionModeArg) {
        this.executionMode = executionModeArg;
        this.engine = engine(clock);
    }

    RfqEngine engine(final VenueClock venueClock) {
        RfqProcessorPool pool = new RfqProcessorPool(8, 8, new QuoteTypeEnforcer(false, 1));
        QuoteTypeEnforcer enforcer = new QuoteTypeEnforcer(false, 1);
        BestPriceStrategy selection = new BestPriceStrategy();
        RfqEngine e = new RfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                new RfqEventPublisher(journal, new RfqEngineTestSupport.AlwaysHeldLeaseManager()),
                selection, RfqTradeReporter.none(), null, timerPublisher, enforcer, 8, true, true, 0, executionMode,
                30, 0, 120L, venueClock);
        e.setCommandLog(log);
        // ADR 065 (box 1): under [RfqReplayExtension], the log is replayed after the test.
        RfqReplayCheck.Run run = RfqReplayCheck.register(e, journal, RfqReplayCheck.EngineArgs.of(pool, enforcer,
                selection, 8, true, true, 0, executionMode, 30, 0, 120L));
        if (run != null) {
            run.log(log);
        }
        return e;
    }

    // --- commands ---------------------------------------------------------------------------------------

    void send(final RfqCommand command) {
        engine.onCommand(command);
    }

    void logons() {
        send(logon(DEALER_A, "DLR-A", true, FIRM_AC));
        send(logon(DEALER_B, "DLR-B", true, FIRM_B));
        send(logon(DEALER_C, "DLR-C", true, FIRM_AC));
        send(logon(REQUESTER, "BUY-SIDE", false, FIRM_REQUESTER));
    }

    static TestRfqCommand logon(final int session, final String compId, final boolean deals, final int firm) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 8;
        c.sessionId = session;
        c.compId = compId;
        c.firmDeals = deals;
        c.firmId = firm;
        return c;
    }

    static TestRfqCommand logoff(final int session, final boolean withdraw) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 7;
        c.sessionId = session;
        c.side = withdraw ? 1 : 0;
        return c;
    }

    static RfqInstrumentTerms terms(final boolean sealed) {
        return new RfqInstrumentTerms(RfqDisclosure.ANONYMOUS, RfqDealerFeedback.TRADED_AWAY, true, 0L,
                RfqQuoteLife.PAST_CLOSE, 8, 1, 1, false, sealed, RfqWindowType.TIMER, WINDOW_MS, 1,
                RfqInstrumentTerms.EVERY_DEALER, List.of());
    }

    /// A one-way buy request, LIVE: the requester may accept while quoting is open.
    void request() {
        request(INSTRUMENT);
    }

    void request(final int instrument) {
        TestRfqCommand c = TestRfqCommand.quoteRequest(0L, REQUESTER, instrument, 0, QTY);
        c.terms = terms(false);
        c.firmId = FIRM_REQUESTER;
        c.accountId = REQUESTER_ACCOUNT;
        send(c);
    }

    void quote(final int dealer, final long rfqId, final long offer) {
        quote(dealer, rfqId, offer, 0L, 0);
    }

    void quote(final int dealer, final long rfqId, final long offer, final long validUntil, final int account) {
        TestRfqCommand c = TestRfqCommand.quote(rfqId, dealer, 0L, offer - 1_000L, offer, QTY, 1);
        c.expireTimeMs = validUntil;
        c.accountId = account;
        send(c);
    }

    void hit(final long rfqId, final long quoteId) {
        send(TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId));
    }

    void counter(final long rfqId, final long quoteId, final long offer) {
        TestRfqCommand c = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId);
        c.side = RfqCommand.RESPONSE_COUNTER;
        c.askPrice = offer;
        send(c);
    }

    void dealerAccepts(final int dealer, final long rfqId, final long quoteId) {
        TestRfqCommand a = new TestRfqCommand();
        a.commandType = 4;
        a.sessionId = dealer;
        a.rfqId = rfqId;
        a.quoteId = quoteId;
        a.side = RfqCommand.RESPONSE_DEALER_ACCEPTS;
        send(a);
    }

    void cancel(final int dealer, final long rfqId, final long quoteId) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 3;
        c.sessionId = dealer;
        c.rfqId = rfqId;
        c.quoteId = quoteId;
        send(c);
    }

    void instrumentClosed(final boolean halted) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 9;
        c.instrumentId = INSTRUMENT;
        c.side = halted ? 1 : 0;
        send(c);
    }

    void eodCut(final long date) {
        eodCut(date, 0L);
    }

    /// ADR 067: a day cut carrying its venue command id.
    void eodCut(final long date, final long venueCommandId) {
        send(cut(date, venueCommandId));
    }

    /// ADR 067 (T-0617): an `EOD_CUT` command, its venue command id in `rfqId`.
    static TestRfqCommand cut(final long date, final long venueCommandId) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 13;
        c.quantity = date;
        c.rfqId = venueCommandId;
        return c;
    }

    void answer(final long checkId, final int verdict, final String text, final int scopeKind, final int scopeId) {
        send(TestRfqCommand.riskAnswer(checkId, verdict, text, scopeKind, scopeId));
    }

    void pass(final long checkId) {
        answer(checkId, RfqCommand.RISK_PASS, "", RfqCommand.BLOCKED_SCOPE_NONE, 0);
    }

    void refuse(final long checkId, final int verdict, final String text) {
        answer(checkId, verdict, text, RfqCommand.BLOCKED_SCOPE_NONE, 0);
    }

    /// Moves the clock to `at` and applies every timer due then, in deadline order.
    void fireTimers(final long at) {
        now.set(at);
        timers.sent().clear();
        timerPublisher.fireExpired(at);
        List.copyOf(timers.sent()).forEach(this::send);
    }

    /// A run's settings: the test's start command's.
    static RfqRunSettings settings(final int maxRfqs, final int maxDealers, final int mode, final int dealerLimit) {
        return new RfqRunSettings(RfqRunSettings.RESTART_END, maxRfqs, maxDealers, 0, 16, 120L, 0L, 120_000L, 30, 0,
                RfqEngine.DEFAULT_RISK_ANSWER_TIMEOUT_MS, true, true, 0, mode, false, 1, 1,
                RfqRunSettings.SELECTION_BEST_PRICE, 0d, 0d, false, false, 0, -1, Long.MAX_VALUE, false, dealerLimit);
    }

    /// The run starts with `settings` (its start command logged first).
    void startWith(final RfqRunSettings settings) {
        engine.start(RfqCommandSource.EMPTY, journal.readerAfter(0), RfqEventComparator.FIELDS, settings);
    }

    // --- the journal ------------------------------------------------------------------------------------

    List<RfqEvent> events() {
        return journal.all();
    }

    List<RfqEvent> of(final int type) {
        return journal.all().stream().filter(e -> e.eventType() == type).toList();
    }

    List<RfqEvent> after(final int from) {
        List<RfqEvent> all = journal.all();
        return all.subList(from, all.size());
    }

    List<Integer> typesAfter(final int from) {
        return after(from).stream().map(RfqEvent::eventType).toList();
    }

    RfqEvent lastCheck() {
        return of(RfqEvent.RISK_CHECK).getLast();
    }

    long lastCheckId() {
        return lastCheck().checkId();
    }

    int size() {
        return journal.all().size();
    }

    // --- the replay -------------------------------------------------------------------------------------

    /// ADR 065 (section 5): the command log replayed into a new engine on another clock makes every event the
    /// journal holds (the start refuses otherwise) and reaches the same state.
    void assertReplayEqual() {
        int events = size();
        int pending = engine.pendingCheckCount();
        boolean cut = engine.cutHeld();
        List<Long> open = openRfqs(engine);
        RfqEngine replay = engine(new VenueClock() {
            @Override public long millis() { return START - 86_400_000L; }
            @Override public double rate() { return 1.0d; }
            @Override public void onAdjust(final Runnable listener) { }
        });
        replay.start(log, journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_REBUILD));
        assertThat(size()).as("the replay made the journal's events").isEqualTo(events);
        assertThat(replay.pendingCheckCount()).isEqualTo(pending);
        assertThat(replay.cutHeld()).isEqualTo(cut);
        assertThat(openRfqs(replay)).isEqualTo(open);
    }

    private static List<Long> openRfqs(final RfqEngine e) {
        List<Long> ids = new java.util.ArrayList<>();
        e.forEachOpen(p -> ids.add(p.rfqId()));
        return ids;
    }
}
