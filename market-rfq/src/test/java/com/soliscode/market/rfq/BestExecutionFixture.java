/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;

import com.soliscode.market.api.LeaseManager;
import com.soliscode.market.api.QuoteSelectionStrategy;
import com.soliscode.market.api.RfqBestExecution;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

/// T-0309: an RFQ engine over a list journal and a test clock, three dealers of two firms, for the
/// best-execution tests: each command is taken at the clock's time, and the records are read back from
/// the journal (copied there, as the in-memory journal copies them).
final class BestExecutionFixture {

    static final int REQUESTER = 1;
    static final int REQUESTER_PARTICIPANT = 11;
    static final int DEALER_A = 0x10000001;
    static final int DEALER_B = 0x10000002;
    static final int DEALER_C = 0x10000003;
    static final int FIRM_X = 501;
    static final int FIRM_Y = 502;
    static final int INSTRUMENT = 100;
    static final long START = 1_800_000_000_000L;
    static final int WINDOW_SECONDS = 30;
    static final long QTY = 100L;

    /// The firms behind the dealers: A and C of firm X, B of firm Y.
    static final DealerPolicy FIRMS = new DealerPolicy() {
        @Override
        public int firmOf(final int dealerId) {
            return dealerId == DEALER_B ? FIRM_Y : FIRM_X;
        }

        @Override public boolean isDealerFirm(final int firmId) { return true; }
        @Override public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) { return true; }
        @Override public int minDealers(final int instrumentId) { return 1; }
        @Override public int maxDealers(final int instrumentId) { return Integer.MAX_VALUE; }
        @Override public boolean singleDealerWindow(final int instrumentId) { return false; }
    };

    /// What losing dealers learn (`market.rfq.dealer-feedback`, T-0314); set before an RFQ opens.
    RfqDealerFeedback feedback = RfqDealerFeedback.TRADED_AWAY;

    final AtomicLong now = new AtomicLong(START);
    final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    final ListRfqEventJournal journal;
    final CapturingTransport timers = new CapturingTransport();
    final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    final RfqProcessorPool pool = new RfqProcessorPool(4, 8, new QuoteTypeEnforcer(false, 1));
    boolean leaseHeld = true;
    final LeaseManager lease = new LeaseManager() {
        @Override public long tryAcquire() { return 1L; }
        @Override public void heartbeat(final long fencingToken) { }
        @Override public void release(final long fencingToken) { }
        @Override public boolean isHeld() { return leaseHeld; }
        @Override public long currentFencingToken() { return 1L; }
    };
    final RfqEventPublisher publisher;
    /// ADR 065: the command log, which the next run's start replays.
    final RfqEngineTestSupport.RecordingCommandLog log;
    TestRfqEngine engine;

    BestExecutionFixture() {
        this(new ListRfqEventJournal(), new RfqEngineTestSupport.RecordingCommandLog());
    }

    /// A fixture over the journal and command log given: the next run of a venue, for a restart.
    BestExecutionFixture(final ListRfqEventJournal journalArg, final RfqEngineTestSupport.RecordingCommandLog logArg) {
        this.journal = journalArg;
        this.log = logArg;
        this.publisher = new RfqEventPublisher(journalArg, lease);
    }

    /// ADR 065: the next run of this venue, its engine made (not started; see [#start]), on the same journal
    /// and command log.
    BestExecutionFixture nextRun() {
        BestExecutionFixture next = new BestExecutionFixture(journal, log);
        next.now.set(now.get());
        next.bareEngine(new BestPriceStrategy(), false, 0);
        next.engine.continueFrom(engine);
        return next;
    }

    /// ADR 065: this run's start: the log replayed against the journal, then the start command.
    void start(final int restartMode) {
        engine.start(log, journal.readerAfter(0), RfqEventComparator.FIELDS,
            RfqEngineTestSupport.settings(restartMode));
    }

    /// An EXPLICIT, `LIVE`, best-price engine, the dealers reported.
    TestRfqEngine engine() {
        return engine(new BestPriceStrategy(), false, 0);
    }

    /// An engine with the strategy, mode and quantity policy given, the dealers reported.
    TestRfqEngine engine(final QuoteSelectionStrategy strategy, final boolean autoBest, final int quantityPolicy) {
        bareEngine(strategy, autoBest, quantityPolicy);
        engine.onCommand(dealerUp(DEALER_A, 21));
        engine.onCommand(dealerUp(DEALER_B, 22));
        engine.onCommand(dealerUp(DEALER_C, 23));
        return engine;
    }

    /// An engine that has taken no command yet (to recover a journal first).
    TestRfqEngine bareEngine(final QuoteSelectionStrategy strategy, final boolean autoBest, final int quantityPolicy) {
        engine = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)), publisher,
                new TimerWindowStrategy(WINDOW_SECONDS, null, clock), strategy,
                new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER_A, DEALER_B, DEALER_C}), new int[0]),
                RfqTradeReporter.none(), null, timerPublisher, new QuoteTypeEnforcer(false, 1), 4, true, true,
                quantityPolicy, autoBest ? 1 : 0, 60, 60, 120L, clock);
        engine.setDealerPolicy(new DealerPolicy() {
            @Override public int firmOf(final int dealerId) { return FIRMS.firmOf(dealerId); }
            @Override public boolean isDealerFirm(final int firmId) { return FIRMS.isDealerFirm(firmId); }
            @Override public boolean mayAsk(final int requester, final int dealer) {
                return FIRMS.mayAsk(requester, dealer);
            }
            @Override public int minDealers(final int instrumentId) { return FIRMS.minDealers(instrumentId); }
            @Override public int maxDealers(final int instrumentId) { return FIRMS.maxDealers(instrumentId); }
            @Override public boolean singleDealerWindow(final int instrumentId) {
                return FIRMS.singleDealerWindow(instrumentId);
            }
            @Override public RfqDealerFeedback dealerFeedback(final int instrumentId) { return feedback; }
        });
        engine.configureBestExecution(16, "BEST_PRICE");
        engine.setCommandLog(log);
        return engine;
    }

    static TestRfqCommand dealerUp(final int dealer, final int participant) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 8;
        c.sessionId = 50 + (dealer & 0xF);
        c.dealerId = dealer;
        c.participantId = participant;
        return c;
    }

    /// The requester asks, at `atMs`.
    void request(final long rfqId, final int side, final long atMs) {
        now.set(atMs);
        TestRfqCommand c = TestRfqCommand.quoteRequest(rfqId, REQUESTER, INSTRUMENT, side, QTY);
        c.participantId = REQUESTER_PARTICIPANT;
        c.firmId = 900;
        c.accountId = 7;
        engine.onCommand(c);
    }

    /// A dealer quotes, at `atMs`.
    void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer,
               final long size, final long validUntilMs, final long atMs) {
        now.set(atMs);
        TestRfqCommand q = TestRfqCommand.quote(rfqId, dealer, quoteId, bid, offer, size, 1);
        q.expireTimeMs = validUntilMs;
        engine.onCommand(q);
    }

    /// A dealer quotes the requested size, with no ValidUntilTime, at `atMs`.
    void quote(final long rfqId, final int dealer, final long quoteId, final long bid, final long offer,
               final long atMs) {
        quote(rfqId, dealer, quoteId, bid, offer, QTY, 0L, atMs);
    }

    void accept(final long rfqId, final long quoteId, final long atMs) {
        now.set(atMs);
        engine.onCommand(TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId));
    }

    /// T-0312: an acceptance naming the side the requester takes, FIX Side 1 (buy) or 2 (sell).
    void accept(final long rfqId, final long quoteId, final long atMs, final int fixSide) {
        now.set(atMs);
        engine.onCommand(TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId, fixSide));
    }

    void requesterPass(final long rfqId, final long atMs) {
        now.set(atMs);
        engine.onCommand(TestRfqCommand.requesterPass(rfqId, REQUESTER));
    }

    void dealerPass(final long rfqId, final int dealer, final long atMs) {
        now.set(atMs);
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 6;
        c.sessionId = dealer;
        c.rfqId = rfqId;
        engine.onCommand(c);
    }

    void dealerCancel(final long rfqId, final int dealer, final long quoteId, final long atMs) {
        now.set(atMs);
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 3;
        c.sessionId = dealer;
        c.rfqId = rfqId;
        c.quoteId = quoteId;
        engine.onCommand(c);
    }

    /// A dealer disconnects with `rfq-cancel-on-disconnect` on.
    void dealerDown(final int dealer, final long atMs) {
        now.set(atMs);
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 7;
        c.sessionId = 50 + (dealer & 0xF);
        c.dealerId = dealer;
        c.side = 1;
        engine.onCommand(c);
    }

    void instrumentClosed(final long atMs) {
        now.set(atMs);
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 9;
        c.instrumentId = INSTRUMENT;
        engine.onCommand(c);
    }

    /// Fires the timers due at `atMs` of the type given (1 window, 2 quote expiry, 3 selection), and
    /// only those: the others stay queued.
    void fire(final int timerType, final long atMs) {
        now.set(atMs);
        timers.sent().clear();
        timerPublisher.fireExpired(atMs);
        for (final RfqCommand timer : timers.sent().toArray(new RfqCommand[0])) {
            if (timer.timerType() == timerType) {
                engine.onCommand(timer);
            }
        }
    }

    /// Quoting closes, at the window's end.
    void closeQuoting() {
        fire(1, START + WINDOW_SECONDS * 1000L);
    }

    /// Every record journaled, in order.
    List<RfqBestExecution> records() {
        return journal.all().stream().filter(e -> e.eventType() == RfqEvent.BEST_EXECUTION)
                .map(e -> RfqBestExecution.copyOf(Objects.requireNonNull(e.bestExecution()))).toList();
    }

    /// The only record journaled.
    RfqBestExecution record() {
        List<RfqBestExecution> all = records();
        if (all.size() != 1) {
            throw new AssertionError("expected one record, found " + all.size());
        }
        return all.get(0);
    }

    /// A record's quote by its id.
    static RfqBestExecution.QuoteLine quoteOf(final RfqBestExecution record, final long quoteId) {
        return record.quotes().stream().filter(q -> q.quoteId() == quoteId).reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError("no quote " + quoteId));
    }
}
