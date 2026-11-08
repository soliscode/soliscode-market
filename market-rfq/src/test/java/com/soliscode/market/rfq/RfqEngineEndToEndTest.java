package com.soliscode.market.rfq;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.NoopTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.AnonymousStrategy;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.FirstResponseStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// Phase 9 — drives the `RfqEngine` through full lifecycles via {@link
/// RfqEngine#onCommand}, capturing emitted events through a subclassed
/// `RfqEventPublisher`. The W-4 (FirstResponseStrategy) window is used so the
/// window closes immediately on the first quote and no timer thread is required.
///
/// Scenarios covered (Test Coverage Plan §9 — RfqEngineEndToEndTest):
///
///   - Happy path: QuoteRequest → Quote → HIT_LIFT → EXECUTED, two TradeExecuted
///       events (requester and dealer) and processor returned to pool.
///   - Pool exhaustion: a QuoteRequest with no available pool processor produces
///       a `Reject` event for the requester (AC-RFQ-87).
///   - Requester pass: produces an RFQ_CANCELLED transition (AC-RFQ-39).
///   - Requester cancel from OPEN: produces an RFQ_CANCELLED transition
///       (AC-RFQ-40).
@Tag("unit")
class RfqEngineEndToEndTest {

    private static final int REQUESTER_SESSION = 1;
    private static final int DEALER_SESSION    = 2;
    private static final int INSTRUMENT        = 100;

    private CapturingRfqEventPublisher publisher;
    private RfqProcessorPool pool;
    private RfqEngine engine;

    @BeforeEach
    void setUp() {
        publisher = new CapturingRfqEventPublisher();
        pool = new RfqProcessorPool(/* maxConcurrentRfqs */ 4, /* maxDealers */ 8,
                new QuoteTypeEnforcer(false, /* default=Tradeable */ 1));
        engine = newEngineWithPool(pool);
    }

    private RfqEngine newEngineWithPool(final RfqProcessorPool poolArg) {
        // FirstResponseStrategy → window closes on first quote so HIT_LIFT can fire
        // without needing a timer thread.
        FirstResponseStrategy windowStrategy = new FirstResponseStrategy(/* maxTimerSeconds */ 60);
        var selectionStrategy = new BestPriceStrategy();
        var anonymizationStrategy = new AnonymousStrategy();

        // Single dealer, allowed for INSTRUMENT.
        DealerRouter dealerRouter = new DealerRouter(
                Map.of(INSTRUMENT, new int[] { DEALER_SESSION }),
                new int[] { DEALER_SESSION });

        // Trade reporter with null fill queue → reportTrade short-circuits and the
        // fillsDroppedCounter is never read, so a null is safe on this path.
        RfqTradeReporter tradeReporter = RfqTradeReporter.none();

        RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(new NoopTransport());

        RfqCommandConsumer commandConsumer = new RfqCommandConsumer(
                new org.jctools.queues.MpscArrayQueue<>(16));

        return new RfqEngine(
                poolArg,
                commandConsumer,
                publisher,
                windowStrategy,
                selectionStrategy,
                anonymizationStrategy,
                dealerRouter,
                tradeReporter,
                /* leaseHolder */ null, // never read by RfqEngine itself
                timerPublisher,
                new QuoteTypeEnforcer(false, 1),
                /* maxConcurrentRfqs */ 4,
                /* allowDealerQuoteUpdate */ false,
                /* allowNegotiation */ false,
                /* doneAwayNotification */ false,
                /* quantityMatchingPolicy = EXACT */ 0,
                /* executionMode = EXPLICIT */ 0,
                /* selectionTimeoutSeconds */ 0,
                /* negotiationTimeoutSeconds */ 0,
                /* maxTimerSeconds */ 60L);
    }

    /// ---------------------------------------------------------------------
    /// 1. Happy path: QuoteRequest → Quote → HIT_LIFT → EXECUTED
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should complete full lifecycle quote request quote hit lift ends with trade executed")
    void shouldCompleteFullLifecycleQuoteRequestQuoteHitLiftEndsWithTradeExecuted() {
        long rfqId = 42L;
        long quoteId = 7001L;
        long quantity = 100L;
        long bidPx = 10_0000L; // 10.00
        long askPx = 10_0500L; // 10.05
        int requesterSide = 0; // BUY

        engine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, requesterSide, quantity));

        // The dealer should have been invited via QuoteRequestBroadcast.
        assertThat(publisher.eventsByMethod("Invitation"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.targetSessionId()).isEqualTo(DEALER_SESSION);
                    assertThat(e.rfqId()).isEqualTo(rfqId);
                    assertThat(e.instrumentId()).isEqualTo(INSTRUMENT);
                    assertThat(e.side()).isEqualTo(requesterSide);
                    assertThat(e.quantity()).isEqualTo(quantity);
                });

        engine.onCommand(TestRfqCommand.quote(
                rfqId, DEALER_SESSION, quoteId, bidPx, askPx, quantity, /* Tradeable */ 1));

        // Dealer should be acknowledged with a QuoteStatusUpdate(0=Accepted).
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .anySatisfy(e -> {
                    assertThat(e.targetSessionId()).isEqualTo(DEALER_SESSION);
                    assertThat(e.quoteId()).isEqualTo(quoteId);
                    assertThat(e.status()).isEqualTo(0); // Accepted
                });

        // FirstResponseStrategy closes the window on the first quote → state is
        // QUOTES_PRESENTED. Now the requester hits the quote.
        engine.onCommand(TestRfqCommand.hitLift(rfqId, REQUESTER_SESSION, quoteId));

        List<CapturedEvent> trades = publisher.eventsByMethod("TradeExecuted");
        // Two TradeExecuted events: one for the requester, one for the (anonymized)
        // dealer side.
        assertThat(trades).hasSize(2);
        assertThat(trades).anyMatch(e -> e.targetSessionId() == REQUESTER_SESSION
                && e.rfqId() == rfqId
                && e.instrumentId() == INSTRUMENT
                && e.side() == requesterSide
                && e.price() == askPx
                && e.quantity() == quantity);
        // The dealer-side TradeExecuted should carry the opposite side. Under the
        // ANONYMOUS strategy the targetSessionId is masked, so we check by rfqId
        // and side instead of by sessionId.
        assertThat(trades).anyMatch(e -> e.rfqId() == rfqId
                && e.side() == 1 /* opposite of BUY */
                && e.price() == askPx
                && e.quantity() == quantity);

        // Processor must be released back to the pool on EXECUTED.
        assertThat(pool.available()).isEqualTo(4);
    }

    /// ---------------------------------------------------------------------
    /// 2. Pool exhaustion → Reject (AC-RFQ-87)
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should reject quote request when processor pool exhausted")
    void shouldRejectQuoteRequestWhenProcessorPoolExhausted() {
        // Drain the pool by opening four RFQs (each one keeps a processor in OPEN
        // until terminal). Use distinct rfqIds so the registry stays consistent.
        for (long rfqId = 1; rfqId <= 4; rfqId++) {
            engine.onCommand(TestRfqCommand.quoteRequest(
                    rfqId, REQUESTER_SESSION, INSTRUMENT, /* BUY */ 0, 50L));
        }
        assertThat(pool.available()).isZero();

        publisher.events().clear();

        // 5th request: pool is empty → Reject for capacity exceeded.
        engine.onCommand(TestRfqCommand.quoteRequest(
                5L, REQUESTER_SESSION, INSTRUMENT, 0, 50L));

        assertThat(publisher.eventsByMethod("RequestRejected"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.targetSessionId()).isEqualTo(REQUESTER_SESSION);
                    assertThat(e.rfqId()).isEqualTo(5L);
                    assertThat(e.text()).isEqualTo("RFQ capacity exceeded");
                });
    }

    /// ---------------------------------------------------------------------
    /// 3. Requester PASS → RFQ CANCELLED (AC-RFQ-39)
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should cancel rfq when requester sends pass")
    void shouldCancelRfqWhenRequesterSendsPass() {
        long rfqId = 99L;
        engine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, /* BUY */ 0, 100L));

        engine.onCommand(TestRfqCommand.quote(
                rfqId, DEALER_SESSION, 8001L, 10_0000L, 10_0500L, 100L, 1));

        publisher.events().clear();
        engine.onCommand(TestRfqCommand.requesterPass(rfqId, REQUESTER_SESSION));

        // The dealer with an active quote should receive a QuoteStatusExpired
        // notification (notifyAllDealersExpired path).
        assertThat(publisher.eventsByMethod("DealerNotice"))
                .anyMatch(e -> e.targetSessionId() == DEALER_SESSION && e.rfqId() == rfqId);

        // Pool slot reclaimed.
        assertThat(pool.available()).isEqualTo(4);
    }

    /// ---------------------------------------------------------------------
    /// 4. Requester QuoteCancel from OPEN → RFQ CANCELLED (AC-RFQ-40)
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should not cancel the rfq when the requester sends quote cancel")
    void shouldNotCancelTheRfqWhenTheRequesterSendsQuoteCancel() {
        long rfqId = 1234L;
        engine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, /* BUY */ 0, 100L));

        publisher.events().clear();
        engine.onCommand(TestRfqCommand.requesterCancel(rfqId, REQUESTER_SESSION));

        // T-0301 (ADR 047): a QuoteCancel withdraws its sender's own quotes; the requester has none,
        // and ends its RFQ with QuoteResponse Pass instead. The RFQ is still open.
        assertThat(pool.available()).isEqualTo(3);
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .singleElement().satisfies(e -> assertThat(e.status()).as("Quote Not Found").isEqualTo(9));
    }

    /// ---------------------------------------------------------------------
    /// 5. Unknown command type → ignored, no crash
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should ignore unknown command type without exception")
    void shouldIgnoreUnknownCommandTypeWithoutException() {
        TestRfqCommand unknown = new TestRfqCommand();
        unknown.commandType = 99;

        engine.onCommand(unknown); // must not throw

        assertThat(publisher.events()).isEmpty();
    }

    /// ---------------------------------------------------------------------
    /// 6. Quote for unknown RFQ → QuoteReject
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should reject quote when rfq not found")
    void shouldRejectQuoteWhenRfqNotFound() {
        TestRfqCommand quote = TestRfqCommand.quote(
                999L, DEALER_SESSION, 1L, 10_0000L, 10_0500L, 100L, 1);

        engine.onCommand(quote);

        // T-0303: an RFQ the engine no longer holds has ended; the dealer's quote is refused naming it.
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.rfqId()).isEqualTo(999L);
                    assertThat(e.quoteId()).isEqualTo(1L);
                    assertThat(e.status()).isEqualTo(5);
                    assertThat(e.text()).isEqualTo("Quote window has closed");
                });
    }

    /// ---------------------------------------------------------------------
    /// 7. QuoteCancel for unknown RFQ → silently ignored
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should report quote not found when a quote cancel names no rfq")
    void shouldReportQuoteNotFoundWhenAQuoteCancelNamesNoRfq() {
        engine.onCommand(TestRfqCommand.requesterCancel(777L, REQUESTER_SESSION));

        // T-0301: the sender is told (QuoteStatus 9), not left guessing.
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .singleElement().satisfies(e -> assertThat(e.status()).isEqualTo(9));
    }

    /// ---------------------------------------------------------------------
    /// 8. QuoteResponse (HIT_LIFT) for unknown RFQ → ExecutionReport reject (T-0303)
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should reject quote response when rfq not found")
    void shouldRejectQuoteResponseWhenRfqNotFound() {
        TestRfqCommand hitLift = TestRfqCommand.hitLift(888L, REQUESTER_SESSION, 1L);

        engine.onCommand(hitLift);

        // T-0303: an acceptance of an RFQ that has ended is an ExecutionReport reject.
        assertThat(publisher.eventsByMethod("ResponseRejected"))
                .singleElement()
                .satisfies(e -> assertThat(e.rfqId()).isEqualTo(888L));
    }

    /// ---------------------------------------------------------------------
    /// 9. QuoteResponse DONE_AWAY → treated same as PASS
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should cancel rfq when requester sends done away")
    void shouldCancelRfqWhenRequesterSendsDoneAway() {
        long rfqId = 55L;
        engine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));
        engine.onCommand(TestRfqCommand.quote(
                rfqId, DEALER_SESSION, 7777L, 10_0000L, 10_0500L, 100L, 1));

        publisher.events().clear();
        TestRfqCommand doneAway = new TestRfqCommand();
        doneAway.commandType = 4; // QuoteResponse
        doneAway.sessionId = REQUESTER_SESSION;
        doneAway.rfqId = rfqId;
        doneAway.side = 6; // DONE_AWAY
        engine.onCommand(doneAway);

        assertThat(pool.available()).isEqualTo(4);
    }

    /// ---------------------------------------------------------------------
    /// 10. Timer expiry: WINDOW_EXPIRED fires and releases processor
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should expire rfq on window expired timer")
    void shouldExpireRfqOnWindowExpiredTimer() {
        long rfqId = 66L;
        engine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));

        // Simulate timer expiry from the sequencer
        TestRfqCommand timerCmd = new TestRfqCommand();
        timerCmd.commandType = 5; // TIMER_EXPIRY
        timerCmd.rfqId = rfqId;
        timerCmd.timerType = 1; // WINDOW_EXPIRED
        engine.onCommand(timerCmd);

        assertThat(pool.available()).isEqualTo(4); // processor returned
    }

    /// ---------------------------------------------------------------------
    /// 11. Timer expiry: SELECTION_TIMEOUT fires and releases processor
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should expire rfq on selection timeout timer")
    void shouldExpireRfqOnSelectionTimeoutTimer() {
        RfqProcessorPool pool2 = new RfqProcessorPool(4, 8,
                new QuoteTypeEnforcer(false, 1));
        RfqEngine engineWithTimeout = new RfqEngine(
                pool2,
                new RfqCommandConsumer(new org.jctools.queues.MpscArrayQueue<>(16)),
                publisher,
                new FirstResponseStrategy(60),
                new BestPriceStrategy(),
                new AnonymousStrategy(),
                new DealerRouter(Map.of(INSTRUMENT, new int[]{DEALER_SESSION}),
                        new int[]{DEALER_SESSION}),
                RfqTradeReporter.none(),
                null,
                new RfqTimerCommandPublisher(new NoopTransport()),
                new QuoteTypeEnforcer(false, 1),
                4, false, false, false, 0, 0,
                /* selectionTimeoutSeconds */ 10,
                /* negotiationTimeoutSeconds */ 0,
                60L);

        long rfqId = 77L;
        engineWithTimeout.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));
        engineWithTimeout.onCommand(TestRfqCommand.quote(
                rfqId, DEALER_SESSION, 8888L, 10_0000L, 10_0500L, 100L, 1));

        TestRfqCommand timerCmd = new TestRfqCommand();
        timerCmd.commandType = 5;
        timerCmd.rfqId = rfqId;
        timerCmd.timerType = 3; // SELECTION_TIMEOUT
        engineWithTimeout.onCommand(timerCmd);

        assertThat(pool2.available()).isEqualTo(4);
    }

    /// ---------------------------------------------------------------------
    /// 12. Timer expiry for unknown RFQ → silently ignored
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should ignore timer expiry when rfq not found")
    void shouldIgnoreTimerExpiryWhenRfqNotFound() {
        TestRfqCommand timerCmd = new TestRfqCommand();
        timerCmd.commandType = 5;
        timerCmd.rfqId = 9999L;
        timerCmd.timerType = 1;

        engine.onCommand(timerCmd); // no throw

        assertThat(publisher.events()).isEmpty();
    }

    /// ---------------------------------------------------------------------
    /// 13. Unknown timer type → logged, not crashed
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should ignore unknown timer type without exception")
    void shouldIgnoreUnknownTimerTypeWithoutException() {
        long rfqId = 101L;
        engine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));

        TestRfqCommand timerCmd = new TestRfqCommand();
        timerCmd.commandType = 5;
        timerCmd.rfqId = rfqId;
        timerCmd.timerType = 99; // unknown

        engine.onCommand(timerCmd); // must not throw or release prematurely
    }

    /// ---------------------------------------------------------------------
    /// 14. AUTO_BEST mode executes immediately when window closes on first quote
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should auto execute when execution mode is auto best")
    void shouldAutoExecuteWhenExecutionModeIsAutoBest() {
        RfqProcessorPool autoBestPool = new RfqProcessorPool(4, 8,
                new QuoteTypeEnforcer(false, 1));
        CapturingRfqEventPublisher autoBestPublisher = new CapturingRfqEventPublisher();
        RfqEngine autoBestEngine = new RfqEngine(
                autoBestPool,
                new RfqCommandConsumer(new org.jctools.queues.MpscArrayQueue<>(16)),
                autoBestPublisher,
                new FirstResponseStrategy(60),
                new BestPriceStrategy(),
                new AnonymousStrategy(),
                new DealerRouter(Map.of(INSTRUMENT, new int[]{DEALER_SESSION}),
                        new int[]{DEALER_SESSION}),
                RfqTradeReporter.none(),
                null,
                new RfqTimerCommandPublisher(new NoopTransport()),
                new QuoteTypeEnforcer(false, 1),
                4, false, false, false, 0,
                /* executionMode = AUTO_BEST */ 1,
                0, 0, 60L);

        long rfqId = 200L;
        autoBestEngine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));
        autoBestEngine.onCommand(TestRfqCommand.quote(
                rfqId, DEALER_SESSION, 5000L, 10_0000L, 10_0500L, 100L, 1));

        // In AUTO_BEST mode, quote closes window (FirstResponse) and auto-executes,
        // transitioning the processor to EXECUTED and releasing it back to the pool.
        assertThat(autoBestPool.available()).isEqualTo(4);
    }

    /// ---------------------------------------------------------------------
    /// 15. Unknown QuoteRespType → logged, processor not released
    /// ---------------------------------------------------------------------

    @Test
    @DisplayName("should ignore unknown quote resp type without exception")
    void shouldIgnoreUnknownQuoteRespTypeWithoutException() {
        long rfqId = 300L;
        engine.onCommand(TestRfqCommand.quoteRequest(
                rfqId, REQUESTER_SESSION, INSTRUMENT, 0, 100L));

        TestRfqCommand badResp = new TestRfqCommand();
        badResp.commandType = 4; // QuoteResponse
        badResp.rfqId = rfqId;
        badResp.side = 99; // unknown QuoteRespType
        engine.onCommand(badResp); // must not throw

        // Processor should still be in registry (RFQ not terminated)
        assertThat(pool.available()).isLessThan(4);
    }
}
