/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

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
import com.soliscode.market.rfq.RfqEngineTestSupport.QuoteLifePolicy;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0361 (Feature 011 design "Timers set by the requester and the dealer"): the requester's ExpireTime
/// within `quote-window.min-timer-seconds` and `max-timer-seconds`, raised to the minimum and cut to the
/// maximum; a dealer's ValidUntilTime after quoting's close taken under quote life PAST_CLOSE (the
/// default) and refused under END_AT_CLOSE; the quote then expiring after the close, both sides told;
/// its timer armed at most `max-timer-seconds` ahead.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineClientTimersTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 0x10000001;
    private static final int OTHER_DEALER = 0x10000002;
    private static final int INSTRUMENT = 100;
    private static final int OTHER_INSTRUMENT = 200;
    private static final long START = 1_800_000_000_000L;
    private static final int WINDOW_SECONDS = 60;
    private static final long MAX_TIMER_SECONDS = 120;
    private static final long MIN_TIMER_SECONDS = 10;
    private static final long LIST = 50L;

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
    private final QuoteLifePolicy policy = new QuoteLifePolicy(RfqQuoteLife.PAST_CLOSE);
    private final TestRfqEngine engine = engine();

    private TestRfqEngine engine() {
        int[] both = {DEALER, OTHER_DEALER};
        DealerRouter dealerRouter = new DealerRouter(Map.of(INSTRUMENT, both, OTHER_INSTRUMENT, both), both);
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), new BestPriceStrategy(),
                dealerRouter, RfqTradeReporter.none(), null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), 4, true, false, 0, 0, 0, 0, MAX_TIMER_SECONDS, clock);
        e.setDealerPolicy(policy);
        e.setMinWindowSeconds(MIN_TIMER_SECONDS);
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

    private long closeOf(final long rfqId) {
        return publisher.eventsByMethod("RequestAccepted").stream().filter(e -> e.rfqId() == rfqId)
                .findFirst().orElseThrow().price();
    }

    private long windowClose() {
        return START + WINDOW_SECONDS * 1000L;
    }

    // --- the requester's window ---

    @Test
    @DisplayName("an expire time closer than the minimum is raised to it, and the acknowledgement says so")
    void anExpireTimeCloserThanTheMinimumIsRaisedToItAndTheAcknowledgementSaysSo() {
        open(1, START + 2_000L);

        assertThat(closeOf(1)).isEqualTo(START + MIN_TIMER_SECONDS * 1000L);
        timersFireAt(START + 2_000L);
        quote(1, DEALER, 11, 100_000L, 0);
        assertThat(publisher.eventsByMethod("QuotePresented")).as("still quoting at the time asked").hasSize(1);

        timersFireAt(START + MIN_TIMER_SECONDS * 1000L);
        quote(1, OTHER_DEALER, 12, 99_000L, 0);
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Quote window has closed"));
    }

    @Test
    @DisplayName("an expire time between the minimum and the maximum is kept")
    void anExpireTimeBetweenTheMinimumAndTheMaximumIsKept() {
        open(1, START + 30_000L);

        assertThat(closeOf(1)).isEqualTo(START + 30_000L);
    }

    @Test
    @DisplayName("an expire time beyond the maximum is cut to it, with a minimum set")
    void anExpireTimeBeyondTheMaximumIsCutToItWithAMinimumSet() {
        open(1, START + 3_600_000L);

        assertThat(closeOf(1)).isEqualTo(START + MAX_TIMER_SECONDS * 1000L);
    }

    @Test
    @DisplayName("a request without expire time keeps the instrument's window whatever the minimum")
    void aRequestWithoutExpireTimeKeepsTheInstrumentsWindowWhateverTheMinimum() {
        engine.setMinWindowSeconds(WINDOW_SECONDS + 30L);
        open(1, 0);

        assertThat(closeOf(1)).isEqualTo(windowClose());
    }

    @Test
    @DisplayName("a list's line with an expire time closer than the minimum is raised, each line on its own")
    void aListsLineWithAnExpireTimeCloserThanTheMinimumIsRaisedEachLineOnItsOwn() {
        TestRfqCommand list = TestRfqCommand.quoteList(LIST, REQUESTER)
                .line(51L, INSTRUMENT, 1, 100L)
                .line(52L, OTHER_INSTRUMENT, 1, 100L)
                .line(53L, INSTRUMENT, 2, 100L);
        list.lines.get(0).expireTimeMs = START + 1_000L;
        list.lines.get(1).expireTimeMs = START + 40_000L;
        engine.onCommand(list);

        assertThat(closeOf(51L)).as("raised").isEqualTo(START + MIN_TIMER_SECONDS * 1000L);
        assertThat(closeOf(52L)).as("kept").isEqualTo(START + 40_000L);
        assertThat(closeOf(53L)).as("no ExpireTime: the instrument's window").isEqualTo(windowClose());
    }

    // --- the dealer's quote life ---

    @Test
    @DisplayName("under PAST_CLOSE a quote valid past the close is taken, shown and accepted after the close")
    void underPastCloseAQuoteValidPastTheCloseIsTakenShownAndAcceptedAfterTheClose() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, windowClose() + 30_000L);

        assertThat(publisher.eventsForSession(DEALER)).noneSatisfy(e -> assertThat(e.status()).isEqualTo(5));
        assertThat(publisher.eventsByMethod("QuotePresented")).singleElement()
                .satisfies(e -> assertThat(e.quoteId()).isEqualTo(11L));

        timersFireAt(windowClose());
        now.set(windowClose() + 10_000L);
        hit(1, 11);

        assertThat(publisher.eventsByMethod("TradeExecuted")).isNotEmpty();
    }

    @Test
    @DisplayName("under PAST_CLOSE a quote expires after the close, both sides are told, and the RFQ ends")
    void underPastCloseAQuoteExpiresAfterTheCloseBothSidesAreToldAndTheRfqEnds() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, windowClose() + 5_000L);
        dealerPass(1, OTHER_DEALER);

        timersFireAt(windowClose());
        assertThat(publisher.eventsByMethod("QuoteExpired")).as("live through the close").isEmpty();

        timersFireAt(windowClose() + 5_000L);

        assertThat(publisher.eventsByMethod("QuoteExpired")).extracting(CapturedEvent::targetSessionId)
                .containsExactlyInAnyOrder(DEALER, REQUESTER);
        assertThat(publisher.eventsByMethod("RfqEnded")).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("All quotes expired"));
    }

    @Test
    @DisplayName("under SEALED and PAST_CLOSE a quote with a valid until time is shown at the close and accepted")
    void underSealedAndPastCloseAQuoteWithAValidUntilTimeIsShownAtTheCloseAndAccepted() {
        engine.setSealedPresentation(instrumentId -> true);
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, windowClose() + 20_000L);
        assertThat(publisher.eventsByMethod("QuotePresented")).as("sealed until the close").isEmpty();

        timersFireAt(windowClose());
        assertThat(publisher.eventsByMethod("QuotePresented")).singleElement()
                .satisfies(e -> assertThat(e.quoteId()).isEqualTo(11L));
        hit(1, 11);

        assertThat(publisher.eventsByMethod("TradeExecuted")).isNotEmpty();
    }

    @Test
    @DisplayName("under END_AT_CLOSE a quote valid past the close is refused")
    void underEndAtCloseAQuoteValidPastTheCloseIsRefused() {
        policy.venue(RfqQuoteLife.END_AT_CLOSE);
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, windowClose() + 1);
        quote(1, OTHER_DEALER, 12, 100_000L, windowClose());

        assertThat(publisher.eventsForSession(DEALER)).filteredOn(e -> e.status() == 5)
                .extracting(CapturedEvent::text).containsExactly("ValidUntilTime (62) is after the RFQ's ExpireTime");
        assertThat(publisher.eventsForSession(OTHER_DEALER)).as("the tie is taken")
                .noneSatisfy(e -> assertThat(e.status()).isEqualTo(5));
    }

    @Test
    @DisplayName("an RFQ keeps the quote life it opened under")
    void anRfqKeepsTheQuoteLifeItOpenedUnder() {
        policy.venue(RfqQuoteLife.END_AT_CLOSE);
        open(1, 0);
        policy.venue(RfqQuoteLife.PAST_CLOSE);
        open(2, 0);

        quote(1, DEALER, 11, 100_000L, windowClose() + 1_000L);
        quote(2, DEALER, 21, 100_000L, windowClose() + 1_000L);

        assertThat(publisher.eventsForSession(DEALER)).filteredOn(e -> e.status() == 5)
                .extracting(CapturedEvent::quoteId).containsExactly(11L);
    }

    @Test
    @DisplayName("a list's lines keep each its own instrument's quote life")
    void aListsLinesKeepEachItsOwnInstrumentsQuoteLife() {
        policy.instrument(OTHER_INSTRUMENT, RfqQuoteLife.END_AT_CLOSE);
        engine.onCommand(TestRfqCommand.quoteList(LIST, REQUESTER)
                .line(51L, INSTRUMENT, 1, 100L)
                .line(52L, OTHER_INSTRUMENT, 1, 100L));

        quote(51L, DEALER, 11, 100_000L, windowClose() + 1_000L);
        quote(52L, DEALER, 12, 100_000L, windowClose() + 1_000L);

        assertThat(publisher.eventsForSession(DEALER)).filteredOn(e -> e.status() == 5)
                .extracting(CapturedEvent::quoteId).containsExactly(12L);
    }

    // --- the expiry timer's horizon ---

    @Test
    @DisplayName("a quote valid beyond max timer seconds is timed at the horizon, re-armed, and expires at its time")
    void aQuoteValidBeyondMaxTimerSecondsIsTimedAtTheHorizonReArmedAndExpiresAtItsTime() {
        long validUntil = START + 300_000L;
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, validUntil);
        dealerPass(1, OTHER_DEALER);
        timersFireAt(windowClose());

        timersFireAt(START + MAX_TIMER_SECONDS * 1000L);
        assertThat(publisher.eventsByMethod("QuoteExpired")).as("not before its time").isEmpty();
        assertThat(timerPublisher.pendingTimerCount()).as("one timer queued, at the next horizon").isEqualTo(1);

        timersFireAt(START + 2 * MAX_TIMER_SECONDS * 1000L);
        assertThat(publisher.eventsByMethod("QuoteExpired")).isEmpty();

        timersFireAt(validUntil);
        assertThat(publisher.eventsByMethod("QuoteExpired")).extracting(CapturedEvent::targetSessionId)
                .containsExactlyInAnyOrder(DEALER, REQUESTER);
        assertThat(timerPublisher.pendingTimerCount()).isZero();
    }

    @Test
    @DisplayName("an ended RFQ's quote timer is never queued beyond the horizon")
    void anEndedRfqsQuoteTimerIsNeverQueuedBeyondTheHorizon() {
        open(1, 0);
        quote(1, DEALER, 11, 100_000L, START + 3_600_000L);
        hit(1, 11);
        assertThat(publisher.eventsByMethod("TradeExecuted")).isNotEmpty();

        timersFireAt(START + MAX_TIMER_SECONDS * 1000L);

        assertThat(timerPublisher.pendingTimerCount()).as("the stale timer fired and was dropped").isZero();
    }
}
