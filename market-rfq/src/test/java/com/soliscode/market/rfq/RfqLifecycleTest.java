/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.assertj.core.groups.Tuple;
import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqQuoteLife;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.MinDealerWindowStrategy;
import com.soliscode.market.rfq.strategy.RequesterControlledStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0303 (RQ-3): the RFQ lifecycle as Feature 011 and api-contracts "RFQ over FIX 4.4" give it.
/// The request's ExpireTime with the venue's cap; quotes shown LIVE or SEALED; a dealer's revision,
/// pass and ValidUntilTime; the RFQ ending as soon as no dealer is left; the selection timeout;
/// AUTO_BEST under every window; disconnects, logons and the instrument's close; QuoteStatusRequest.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqLifecycleTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 0x10000001;
    private static final int OTHER_DEALER = 0x10000002;
    private static final int INSTRUMENT = 100;
    private static final long START = 1_800_000_000_000L;
    private static final int WINDOW_SECONDS = 60;
    private static final long MAX_TIMER_SECONDS = 120;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final CapturingTransport timers = new CapturingTransport();
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    private final RfqProcessorPool pool = new RfqProcessorPool(4, 8, new QuoteTypeEnforcer(false, 1));
    private TestRfqEngine engine = engine(false, 0, new TimerWindowStrategy(WINDOW_SECONDS, null, clock));

    private TestRfqEngine engine(final boolean autoBest, final int selectionTimeoutSeconds,
                             final com.soliscode.market.api.QuoteWindowStrategy window) {
        DealerRouter dealerRouter = new DealerRouter(Map.of(INSTRUMENT, new int[] {DEALER, OTHER_DEALER}),
                new int[] {DEALER, OTHER_DEALER});
        RfqTradeReporter tradeReporter = RfqTradeReporter.none();
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, window, new BestPriceStrategy(), dealerRouter, tradeReporter, null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), 4, true, false, 0, autoBest ? 1 : 0,
                selectionTimeoutSeconds, 0, MAX_TIMER_SECONDS, clock);
        // ADR 065: the participants the tests name at a disconnect are their logons' from the start.
        e.declare(REQUESTER, 500);
        e.declare(DEALER, 600);
        return e;
    }

    // --- helpers ---

    private void open(final long rfqId, final long expireTimeMs) {
        TestRfqCommand request = TestRfqCommand.quoteRequest(rfqId, REQUESTER, INSTRUMENT, 0, 100L);
        request.expireTimeMs = expireTimeMs;
        engine.onCommand(request);
    }

    private void quote(final long rfqId, final int dealer, final long quoteId, final long offer,
                       final long validUntil) {
        TestRfqCommand q = TestRfqCommand.quote(rfqId, dealer, quoteId, offer - 1_000L, offer, 100L, 1);
        q.expireTimeMs = validUntil;
        engine.onCommand(q);
    }

    private void hit(final long rfqId, final long quoteId) {
        engine.onCommand(TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId));
    }

    private void command(final int type, final int sessionId, final int dealerId, final int side,
                         final int instrumentId) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = type;
        c.sessionId = sessionId;
        c.dealerId = dealerId;
        c.side = side;
        c.instrumentId = instrumentId;
        engine.onCommand(c);
    }

    private void dealerPass(final long rfqId, final int dealer) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 6;
        c.sessionId = dealer;
        c.rfqId = rfqId;
        engine.onCommand(c);
    }

    /// Fires the timers due by `atMs` into the engine, as the timer thread and the queue would.
    private void timersFireAt(final long atMs) {
        now.set(atMs);
        timers.sent().clear();
        timerPublisher.fireExpired(atMs);
        for (final RfqCommand timer : timers.sent().toArray(new RfqCommand[0])) {
            engine.onCommand(timer);
        }
    }

    private long windowClose() {
        return START + WINDOW_SECONDS * 1000L;
    }

    // --- ExpireTime ---

    @Test
    @DisplayName("the requests expire time sets when quoting closes")
    void theRequestsExpireTimeSetsWhenQuotingCloses() {
        open(1, START + 5_000L);
        quote(1, DEALER, 11, 100_000L, 0);

        timersFireAt(START + 4_999L);
        assertThat(publisher.eventsByMethod("RfqEnded")).isEmpty();
        assertThat(pool.available()).isEqualTo(3);
        timersFireAt(START + 5_000L);

        engine.onCommand(TestRfqCommand.quote(1, OTHER_DEALER, 12, 99_000L, 100_000L, 100L, 1));
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Quote window has closed"));
    }

    @Test
    @DisplayName("an expire time beyond the cap is capped at max timer seconds")
    void anExpireTimeBeyondTheCapIsCappedAtMaxTimerSeconds() {
        open(1, START + 3_600_000L);

        timersFireAt(START + MAX_TIMER_SECONDS * 1000L - 1);
        assertThat(publisher.eventsByMethod("RfqEnded")).isEmpty();
        timersFireAt(START + MAX_TIMER_SECONDS * 1000L);

        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement()
                .satisfies(e -> assertThat(e.status()).as("Expired").isEqualTo(7));
    }

    // --- LIVE and SEALED ---

    @Test
    @DisplayName("under live a quote can be accepted while quoting is open")
    void underLiveAQuoteCanBeAcceptedWhileQuotingIsOpen() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);

        hit(1, 11);

        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::targetSessionId)
                .containsExactlyInAnyOrder(REQUESTER, DEALER);
        assertThat(pool.available()).as("released").isEqualTo(4);
    }

    @Test
    @DisplayName("under sealed no quote can be accepted before quoting closes")
    void underSealedNoQuoteCanBeAcceptedBeforeQuotingCloses() {
        engine.setSealedPresentation(instrumentId -> true);
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);

        hit(1, 11);

        assertThat(publisher.eventsByMethod("TradeExecuted")).isEmpty();
        assertThat(publisher.eventsByMethod("ResponseRejected")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(REQUESTER);
            assertThat(e.text()).isEqualTo("Quotes are shown when quoting closes");
        });
    }

    // --- quote revision ---

    @Test
    @DisplayName("a revision replaces the quote the requester was shown")
    void aRevisionReplacesTheQuoteTheRequesterWasShown() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        publisher.events().clear();

        quote(1, DEALER, 13, 99_500L, 0);

        assertThat(publisher.eventsForSession(REQUESTER)).extracting(CapturedEvent::method, CapturedEvent::quoteId,
                CapturedEvent::status).containsExactly(Tuple.tuple("QuoteStatusUpdate", 11L, 6),
                Tuple.tuple("QuotePresented", 13L, 1));
        hit(1, 11);
        assertThat(publisher.eventsByMethod("TradeExecuted")).as("the old quote is gone").isEmpty();
        hit(1, 13);
        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::price)
                .containsOnly(99_500L);
    }

    // --- dealer pass and eager expiry ---

    @Test
    @DisplayName("when every dealer passes the rfq ends at once")
    void whenEveryDealerPassesTheRfqEndsAtOnce() {
        open(1, 0);
        dealerPass(1, DEALER);
        assertThat(publisher.eventsByMethod("RfqEnded")).isEmpty();

        dealerPass(1, OTHER_DEALER);

        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement().satisfies(e -> {
            assertThat(e.status()).as("Expired").isEqualTo(7);
            assertThat(e.text()).isEqualTo("No quotes");
        });
        assertThat(publisher.eventsByMethod("DealerNotice")).as("each dealer had its answer").isEmpty();
        assertThat(pool.available()).isEqualTo(4);
    }

    @Test
    @DisplayName("a pass withdraws the dealers quote and is final")
    void aPassWithdrawsTheDealersQuoteAndIsFinal() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        publisher.events().clear();

        dealerPass(1, DEALER);
        quote(1, DEALER, 12, 100_000L, 0);

        assertThat(publisher.eventsForSession(REQUESTER)).singleElement().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(11L);
            assertThat(e.status()).as("Removed from Market").isEqualTo(6);
            assertThat(e.text()).isEqualTo("The dealer passed");
        });
        assertThat(publisher.eventsForSession(DEALER)).last()
                .satisfies(e -> assertThat(e.status()).as("the new quote refused").isEqualTo(5));
    }

    // --- ValidUntilTime ---

    @Test
    @DisplayName("a valid until time in the past or after the rfqs expire time is refused under END_AT_CLOSE")
    void aValidUntilTimeInThePastOrAfterTheRfqsExpireTimeIsRefused() {
        // T-0361: one after the close is refused under END_AT_CLOSE (RfqEngineClientTimersTest: PAST_CLOSE).
        engine.setDealerPolicy(new RfqEngineTestSupport.QuoteLifePolicy(RfqQuoteLife.END_AT_CLOSE));
        open(1, 0);

        quote(1, DEALER, 11, 100_000L, START);
        quote(1, DEALER, 12, 100_000L, windowClose() + 1);

        assertThat(publisher.eventsForSession(DEALER)).filteredOn(e -> e.status() == 5)
                .extracting(CapturedEvent::text)
                .containsExactly("ValidUntilTime (62) has passed",
                        "ValidUntilTime (62) is after the RFQ's ExpireTime");
    }

    @Test
    @DisplayName("a quote past its valid until time expires and cannot be accepted")
    void aQuotePastItsValidUntilTimeExpiresAndCannotBeAccepted() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, START + 2_000L);
        quote(1, OTHER_DEALER, 12, 101_000L, 0);

        now.set(START + 2_000L);
        hit(1, 11);
        assertThat(publisher.eventsByMethod("TradeExecuted")).isEmpty();
        assertThat(publisher.eventsByMethod("ResponseRejected")).singleElement()
                .satisfies(e -> assertThat(e.text()).contains("ValidUntilTime has passed"));
        assertThat(publisher.eventsByMethod("QuoteExpired")).extracting(CapturedEvent::targetSessionId)
                .containsExactlyInAnyOrder(DEALER, REQUESTER);

        timersFireAt(START + 2_000L);
        assertThat(publisher.eventsByMethod("QuoteExpired")).as("expired once").hasSize(2);
    }

    @Test
    @DisplayName("the timer expires a quote and the rfq ends when no dealer is left")
    void theTimerExpiresAQuoteAndTheRfqEndsWhenNoDealerIsLeft() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, START + 2_000L);
        dealerPass(1, OTHER_DEALER);

        timersFireAt(START + 2_000L);

        assertThat(publisher.eventsByMethod("QuoteExpired")).extracting(CapturedEvent::targetSessionId)
                .containsExactlyInAnyOrder(DEALER, REQUESTER);
        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("No quotes"));
    }

    // --- selection timeout ---

    @Test
    @DisplayName("the selection timeout ends an rfq the requester did not accept")
    void theSelectionTimeoutEndsAnRfqTheRequesterDidNotAccept() {
        engine = engine(false, 5, new TimerWindowStrategy(WINDOW_SECONDS, null, clock));
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        timersFireAt(windowClose());
        assertThat(publisher.eventsByMethod("RfqEnded")).isEmpty();

        timersFireAt(windowClose() + 5_000L);

        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Selection timeout expired"));
        // T-0351: the dealer with a quote gets QuoteResponse 3; the one without, the requester's status.
        assertThat(publisher.eventsByMethod("DealerNotice")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::status).containsExactly(Tuple.tuple(DEALER, 3));
        assertThat(publisher.eventsByMethod("DealerRfqEnded")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(OTHER_DEALER, 7, "Selection timeout expired"));
    }

    // --- W-3 ---

    @Test
    @DisplayName("under W3 quoting stays open until the requester accepts")
    void underW3QuotingStaysOpenUntilTheRequesterAccepts() {
        engine = engine(false, 0, new RequesterControlledStrategy(MAX_TIMER_SECONDS, clock));
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        timersFireAt(windowClose());
        quote(1, OTHER_DEALER, 12, 99_000L, 0);
        assertThat(publisher.eventsByMethod("QuotePresented")).hasSize(2);

        hit(1, 12);

        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::price)
                .containsOnly(99_000L);
    }

    // --- AUTO_BEST ---

    @Test
    @DisplayName("auto best executes against the best quote when the timer closes quoting")
    void autoBestExecutesAgainstTheBestQuoteWhenTheTimerClosesQuoting() {
        engine = engine(true, 0, new TimerWindowStrategy(WINDOW_SECONDS, null, clock));
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        quote(1, OTHER_DEALER, 12, 99_000L, 0);
        hit(1, 11);
        assertThat(publisher.eventsByMethod("TradeExecuted")).as("the requester may not accept").isEmpty();

        timersFireAt(windowClose());

        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::quoteId, CapturedEvent::price)
                .containsExactlyInAnyOrder(Tuple.tuple(REQUESTER, 12L, 99_000L),
                        Tuple.tuple(OTHER_DEALER, 12L, 99_000L));
        assertThat(publisher.eventsByMethod("DealerNotice")).singleElement().satisfies(e -> {
            assertThat(e.targetSessionId()).isEqualTo(DEALER);
            assertThat(e.status()).as("Done Away").isEqualTo(5);
        });
        assertThat(publisher.eventsByMethod("QuotePresented")).as("nothing to choose from").isEmpty();
        assertThat(pool.available()).isEqualTo(4);
    }

    @Test
    @DisplayName("auto best under min dealer executes when the threshold is reached")
    void autoBestUnderMinDealerExecutesWhenTheThresholdIsReached() {
        engine = engine(true, 0, new MinDealerWindowStrategy(2, WINDOW_SECONDS, clock));
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        assertThat(publisher.eventsByMethod("TradeExecuted")).isEmpty();

        quote(1, OTHER_DEALER, 12, 99_000L, 0);

        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::price)
                .containsOnly(99_000L);
    }

    @Test
    @DisplayName("auto best under W3 executes at the safety bound")
    void autoBestUnderW3ExecutesAtTheSafetyBound() {
        engine = engine(true, 0, new RequesterControlledStrategy(MAX_TIMER_SECONDS, clock));
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);

        timersFireAt(START + MAX_TIMER_SECONDS * 1000L);

        assertThat(publisher.eventsByMethod("TradeExecuted")).hasSize(2);
    }

    @Test
    @DisplayName("auto best never executes a quote past its valid until time")
    void autoBestNeverExecutesAQuotePastItsValidUntilTime() {
        engine = engine(true, 0, new TimerWindowStrategy(WINDOW_SECONDS, null, clock));
        open(1, 0);
        quote(1, DEALER, 11, 99_000L, windowClose());
        quote(1, OTHER_DEALER, 12, 100_000L, 0);

        // The window closes at the instant the better quote expires: the window timer fires first.
        now.set(windowClose());
        TestRfqCommand close = new TestRfqCommand();
        close.commandType = 5;
        close.timerType = 1;
        close.rfqId = 1;
        engine.onCommand(close);

        assertThat(publisher.eventsByMethod("TradeExecuted")).extracting(CapturedEvent::price)
                .as("the expired quote is not executed").containsOnly(100_000L);
    }

    // --- acceptances after the end ---

    @Test
    @DisplayName("an acceptance after the rfq has ended is refused with its reference")
    void anAcceptanceAfterTheRfqHasEndedIsRefusedWithItsReference() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        hit(1, 11);
        publisher.events().clear();

        TestRfqCommand late = TestRfqCommand.hitLift(1, REQUESTER, 11);
        late.requestRef = 42;
        engine.onCommand(late);
        engine.onCommand(TestRfqCommand.quote(1, OTHER_DEALER, 12, 99_000L, 100_000L, 100L, 1));

        assertThat(publisher.eventsByMethod("ResponseRejected")).singleElement().satisfies(e -> {
            assertThat(e.quantity()).as("the acceptance's reference").isEqualTo(42L);
            assertThat(e.text()).isEqualTo("Quote no longer active: the RFQ has ended");
        });
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).singleElement().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(12L);
            assertThat(e.text()).isEqualTo("Quote window has closed");
        });
    }

    @Test
    @DisplayName("a request on a closed instrument is refused until it opens again")
    void aRequestOnAClosedInstrumentIsRefusedUntilItOpensAgain() {
        command(9, 0, 0, 0, INSTRUMENT);
        open(1, 0);
        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement()
                .satisfies(e -> assertThat(e.status()).as("Exchange Closed").isEqualTo(2));

        command(11, 0, 0, 0, INSTRUMENT);
        open(2, 0);
        assertThat(publisher.eventsByMethod("RequestAccepted")).hasSize(1);
    }

    // --- disconnects, logons, the instrument's close ---

    @Test
    @DisplayName("the requesters disconnect ends its rfqs and every dealer is told")
    void theRequestersDisconnectEndsItsRfqsAndEveryDealerIsTold() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        publisher.events().clear();

        command(7, REQUESTER, 0, 0, 0);

        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement().satisfies(e -> {
            assertThat(e.status()).as("Removed from Market").isEqualTo(6);
            assertThat(e.text()).isEqualTo("Requester disconnected");
        });
        assertThat(publisher.eventsByMethod("DealerNotice")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::status).containsExactly(Tuple.tuple(DEALER, 6));
        // T-0351: a dealer without a quote is told by QuoteStatusReport, 6 with the reason.
        assertThat(publisher.eventsByMethod("DealerRfqEnded")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(OTHER_DEALER, 6, "Requester disconnected"));
        assertThat(pool.available()).as("no slot leaks").isEqualTo(4);
    }

    @Test
    @DisplayName("a dealers disconnect withdraws its quotes then opens its logon gate")
    void aDealersDisconnectWithdrawsItsQuotesThenOpensItsLogonGate() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        publisher.events().clear();

        command(7, 55, DEALER, 1, 0);

        assertThat(publisher.events()).extracting(CapturedEvent::method, CapturedEvent::targetSessionId,
                CapturedEvent::status).containsExactly(Tuple.tuple("QuoteStatusUpdate", REQUESTER, 6),
                Tuple.tuple("WithdrawalsDone", DEALER, 0));
        hit(1, 11);
        assertThat(publisher.eventsByMethod("TradeExecuted")).isEmpty();
    }

    @Test
    @DisplayName("a dealers disconnect with cancel on disconnect off leaves its quotes")
    void aDealersDisconnectWithCancelOnDisconnectOffLeavesItsQuotes() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        publisher.events().clear();

        command(7, 55, DEALER, 0, 0);
        hit(1, 11);

        assertThat(publisher.eventsByMethod("WithdrawalsDone")).isEmpty();
        assertThat(publisher.eventsByMethod("TradeExecuted")).hasSize(2);
    }

    @Test
    @DisplayName("a dealer is away from its disconnect until its next logon")
    void aDealerIsAwayFromItsDisconnectUntilItsNextLogon() {
        engine.setTrackDealerSessions(true);
        command(8, 55, DEALER, 0, 0);
        assertThat(publisher.isAwayDealer(DEALER)).as("logged on").isFalse();

        command(7, 55, DEALER, 0, 0);
        assertThat(publisher.isAwayDealer(DEALER)).as("away, its quotes kept").isTrue();
        assertThat(publisher.isAwayDealer(REQUESTER)).as("not a dealer").isFalse();

        command(8, 56, DEALER, 0, 0);
        assertThat(publisher.isAwayDealer(DEALER)).as("back").isFalse();
    }

    @Test
    @DisplayName("only dealers logged on are invited")
    void onlyDealersLoggedOnAreInvited() {
        engine.setTrackDealerSessions(true);
        command(8, 55, OTHER_DEALER, 0, 0);

        open(1, 0);

        assertThat(publisher.eventsByMethod("Invitation")).extracting(CapturedEvent::targetSessionId)
                .containsExactly(OTHER_DEALER);
        command(7, 55, OTHER_DEALER, 1, 0);
        open(2, 0);
        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement()
                .satisfies(e -> assertThat(e.status()).as("No Market for Instrument").isEqualTo(8));
    }

    @Test
    @DisplayName("an instrument halt ends its rfqs")
    void anInstrumentHaltEndsItsRfqs() {
        open(1, 0);

        command(9, 0, 0, 1, INSTRUMENT);

        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Instrument halted"));
        assertThat(pool.available()).isEqualTo(4);
    }

    // --- QuoteStatusRequest ---

    @Test
    @DisplayName("a status request reports the live quotes the session may see")
    void aStatusRequestReportsTheLiveQuotesTheSessionMaySee() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        quote(1, OTHER_DEALER, 12, 99_000L, 0);
        publisher.events().clear();

        TestRfqCommand requester = new TestRfqCommand();
        requester.commandType = 10;
        requester.sessionId = REQUESTER;
        requester.requestRef = 7;
        engine.onCommand(requester);
        TestRfqCommand dealer = new TestRfqCommand();
        dealer.commandType = 10;
        dealer.sessionId = 55;
        dealer.dealerId = DEALER;
        dealer.requestRef = 8;
        engine.onCommand(dealer);
        TestRfqCommand nobody = new TestRfqCommand();
        nobody.commandType = 10;
        nobody.sessionId = 56;
        nobody.requestRef = 9;
        engine.onCommand(nobody);

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::quoteId, CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(REQUESTER, 0L, 0, "ref=7 @" + windowClose()),
                        Tuple.tuple(REQUESTER, 11L, 0, "ref=7"), Tuple.tuple(REQUESTER, 12L, 0, "ref=7"),
                        Tuple.tuple(DEALER, 0L, 0, "ref=8 @" + windowClose()), Tuple.tuple(DEALER, 11L, 0, "ref=8"),
                        Tuple.tuple(56, 0L, 9, "ref=9"));
    }

    // --- T-0363: QuoteStatusRequest by request, by quote, by instrument; after a reconnect ---

    private TestRfqCommand statusRequest(final int sessionId, final int dealerId, final int participantId,
                                         final long ref) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 10;
        c.sessionId = sessionId;
        c.dealerId = dealerId;
        c.participantId = participantId;
        c.requestRef = ref;
        return c;
    }

    private void sessionDown(final int sessionId, final int dealerId, final boolean withdraw,
                             final int participantId) {
        TestRfqCommand c = new TestRfqCommand();
        c.commandType = 7;
        c.sessionId = sessionId;
        c.dealerId = dealerId;
        c.side = withdraw ? 1 : 0;
        c.participantId = participantId;
        engine.onCommand(c);
    }

    @Test
    @DisplayName("a status request is narrowed to one rfq one quote or one instrument")
    void aStatusRequestIsNarrowedToOneRfqOneQuoteOrOneInstrument() {
        open(1, 0);
        engine.onCommand(TestRfqCommand.quoteRequest(2, REQUESTER, 200, 0, 100L));
        quote(1, DEALER, 11, 100_000L, 0);
        publisher.events().clear();

        TestRfqCommand byRfq = statusRequest(REQUESTER, 0, 0, 1);
        byRfq.rfqId = 2;
        engine.onCommand(byRfq);
        TestRfqCommand byQuote = statusRequest(REQUESTER, 0, 0, 2);
        byQuote.quoteId = 11;
        engine.onCommand(byQuote);
        TestRfqCommand byInstrument = statusRequest(REQUESTER, 0, 0, 3);
        byInstrument.instrumentId = INSTRUMENT;
        engine.onCommand(byInstrument);
        TestRfqCommand notOwn = statusRequest(56, 0, 0, 4);
        notOwn.rfqId = 1;
        engine.onCommand(notOwn);

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::rfqId, CapturedEvent::quoteId, CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(REQUESTER, 2L, 0L, 0, "ref=1 @" + windowClose()),
                        Tuple.tuple(REQUESTER, 1L, 11L, 0, "ref=2"),
                        Tuple.tuple(REQUESTER, 1L, 0L, 0, "ref=3 @" + windowClose()),
                        Tuple.tuple(REQUESTER, 1L, 11L, 0, "ref=3"),
                        // Not the session's: Quote Not Found, saying nothing of the RFQ.
                        Tuple.tuple(56, 0L, 0L, 9, "ref=4"));
    }

    @Test
    @DisplayName("a dealers invitation is reported open or passed on")
    void aDealersInvitationIsReportedOpenOrPassedOn() {
        open(1, 0);
        dealerPass(1, OTHER_DEALER);
        publisher.events().clear();

        engine.onCommand(statusRequest(70, DEALER, 0, 1));
        engine.onCommand(statusRequest(71, OTHER_DEALER, 0, 2));

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::quoteId, CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(DEALER, 0L, 0, "ref=1 @" + windowClose()),
                        Tuple.tuple(OTHER_DEALER, 0L, 11, "ref=2"));
    }

    @Test
    @DisplayName("after a reconnect the requester is told what its disconnect ended")
    void afterAReconnectTheRequesterIsToldWhatItsDisconnectEnded() {
        open(1, 0);
        sessionDown(REQUESTER, 0, false, 500);
        publisher.events().clear();

        // Its new logon has a new session id; the participant is the same.
        engine.onCommand(statusRequest(2, 0, 500, 1));
        engine.onCommand(statusRequest(3, 0, 501, 2));

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::rfqId, CapturedEvent::quoteId, CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(2, 1L, 0L, 6, "ref=1 " + RfqEngine.REQUESTER_DISCONNECTED),
                        Tuple.tuple(3, 0L, 0L, 9, "ref=2"));
    }

    @Test
    @DisplayName("after a reconnect a dealer is told its quote was withdrawn and what is still open")
    void afterAReconnectADealerIsToldItsQuoteWasWithdrawnAndWhatIsStillOpen() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        sessionDown(70, DEALER, true, 600);
        publisher.events().clear();

        engine.onCommand(statusRequest(77, DEALER, 600, 1));

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::quoteId, CapturedEvent::status, CapturedEvent::price, CapturedEvent::text)
                .containsExactly(Tuple.tuple(DEALER, 0L, 0, 0L, "ref=1 @" + windowClose()),
                        Tuple.tuple(DEALER, 11L, 6, 99_000L, "ref=1 " + RfqEngine.DEALER_DISCONNECTED));
    }

    @Test
    @DisplayName("what a disconnect ended is reported only to a status request naming its instrument rfq or quote")
    void whatADisconnectEndedIsReportedOnlyToAStatusRequestNamingItsInstrumentRfqOrQuote() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        sessionDown(70, DEALER, true, 600);
        publisher.events().clear();

        // A new logon of the dealer's participant, not yet naming itself as the dealer: only what the
        // disconnect ended is its own.
        TestRfqCommand otherInstrument = statusRequest(77, 0, 600, 1);
        otherInstrument.instrumentId = INSTRUMENT + 1;
        engine.onCommand(otherInstrument);
        TestRfqCommand otherRfq = statusRequest(77, 0, 600, 2);
        otherRfq.rfqId = 2;
        engine.onCommand(otherRfq);
        TestRfqCommand otherQuote = statusRequest(77, 0, 600, 3);
        otherQuote.quoteId = 12;
        engine.onCommand(otherQuote);
        TestRfqCommand named = statusRequest(77, 0, 600, 4);
        named.instrumentId = INSTRUMENT;
        named.rfqId = 1;
        named.quoteId = 11;
        engine.onCommand(named);
        // T-0355: a list's id names its lines, carried on the command.
        TestRfqCommand byList = statusRequest(77, 0, 600, 5);
        byList.rfqId = 50;
        byList.line(1, INSTRUMENT, 0, 100L);
        engine.onCommand(byList);

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::targetSessionId,
                CapturedEvent::rfqId, CapturedEvent::quoteId, CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(77, 0L, 0L, 9, "ref=1"),
                        Tuple.tuple(77, 0L, 0L, 9, "ref=2"),
                        Tuple.tuple(77, 0L, 0L, 9, "ref=3"),
                        Tuple.tuple(77, 1L, 11L, 6, "ref=4 " + RfqEngine.DEALER_DISCONNECTED),
                        Tuple.tuple(77, 1L, 11L, 6, "ref=5 " + RfqEngine.DEALER_DISCONNECTED));
    }

    @Test
    @DisplayName("with cancel on disconnect off a dealers quote is reported live after a reconnect")
    void withCancelOnDisconnectOffADealersQuoteIsReportedLiveAfterAReconnect() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, 0);
        sessionDown(70, DEALER, false, 600);
        publisher.events().clear();

        engine.onCommand(statusRequest(77, DEALER, 600, 1));

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::quoteId,
                CapturedEvent::status).containsExactly(Tuple.tuple(0L, 0), Tuple.tuple(11L, 0));
    }

    @Test
    @DisplayName("what a disconnect ended is reported while the venue remembers its rfq")
    void whatADisconnectEndedIsReportedWhileTheVenueRemembersItsRfq() {
        engine.setRememberedRfqs(2);
        open(1, 0);
        sessionDown(REQUESTER, 0, false, 500);
        engine.onCommand(statusRequest(2, 0, 500, 1));
        engine.onCommand(TestRfqCommand.quoteRequest(2, 9, INSTRUMENT, 0, 100L));
        engine.onCommand(statusRequest(2, 0, 500, 2));
        engine.onCommand(TestRfqCommand.quoteRequest(3, 9, INSTRUMENT, 0, 100L));
        engine.onCommand(statusRequest(2, 0, 500, 3));

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::rfqId,
                CapturedEvent::status, CapturedEvent::text)
                .containsExactly(Tuple.tuple(1L, 6, "ref=1 " + RfqEngine.REQUESTER_DISCONNECTED),
                        Tuple.tuple(1L, 6, "ref=2 " + RfqEngine.REQUESTER_DISCONNECTED),
                        // RFQ 3 opened: the venue remembers RFQs 2 and 3 only.
                        Tuple.tuple(0L, 9, "ref=3"));
    }
}
