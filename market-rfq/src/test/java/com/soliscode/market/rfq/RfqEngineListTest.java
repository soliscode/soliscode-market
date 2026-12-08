/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.jctools.queues.MpscArrayQueue;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0355 (RQ-21, Feature 011 design "Lists"): the engine decides an RFQ list in one step. Each line
/// is an RFQ of its own, checked and opened as a single request; under `reject-mode: INVALID_LINES`
/// a refused line refuses only itself, under `WHOLE_LIST` every line, as one group, with no processor
/// kept; under `invitation: WHOLE_LIST` each dealer's invitations follow every acknowledgement as one
/// group in line order. The list's window and selection timeout, and commands naming a list's id.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineListTest {

    private static final int REQUESTER = 1;
    private static final int DEALER = 0x10000001;
    private static final int OTHER_DEALER = 0x10000002;
    private static final int TWO_DEALERS = 100;
    private static final int CLOSED = 200;
    private static final int ONE_DEALER = 300;
    private static final long LIST = 10L;
    private static final long START = 1_800_000_000_000L;
    private static final int WINDOW_SECONDS = 60;
    private static final int POOL = 4;

    private final AtomicLong now = new AtomicLong(START);
    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return now.get(); }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final CapturingTransport timers = new CapturingTransport();
    private final RfqTimerCommandPublisher timerPublisher = new RfqTimerCommandPublisher(timers);
    private final RfqProcessorPool pool = new RfqProcessorPool(POOL, 8, new QuoteTypeEnforcer(false, 1));
    private final TestRfqEngine engine = engine();

    private TestRfqEngine engine() {
        DealerRouter dealerRouter = new DealerRouter(Map.of(
                TWO_DEALERS, new int[] {DEALER, OTHER_DEALER},
                CLOSED, new int[] {DEALER, OTHER_DEALER},
                ONE_DEALER, new int[] {DEALER}),
                new int[] {DEALER, OTHER_DEALER});
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(WINDOW_SECONDS, null, clock), new BestPriceStrategy(),
                dealerRouter, RfqTradeReporter.none(), null, timerPublisher,
                new QuoteTypeEnforcer(false, 1), POOL, true, false, 0, 0, 0, 0, 120, clock);
        TestRfqCommand closed = new TestRfqCommand();
        closed.commandType = 9;
        closed.instrumentId = CLOSED;
        e.onCommand(closed);
        return e;
    }

    /// A list of the three instruments, lines 11, 12 and 13; line 12's instrument is closed.
    private static TestRfqCommand threeLines() {
        return TestRfqCommand.quoteList(LIST, REQUESTER)
                .line(11L, TWO_DEALERS, 0, 100L)
                .line(12L, CLOSED, 1, 200L)
                .line(13L, ONE_DEALER, 0, 300L);
    }

    /// A list of the two open instruments, lines 11 and 13.
    private static TestRfqCommand twoOpenLines() {
        return TestRfqCommand.quoteList(LIST, REQUESTER)
                .line(11L, TWO_DEALERS, 0, 100L)
                .line(13L, ONE_DEALER, 0, 300L);
    }

    private void timersFireAt(final long atMs) {
        now.set(atMs);
        timers.sent().clear();
        timerPublisher.fireExpired(atMs);
        for (final RfqCommand timer : timers.sent().toArray(new RfqCommand[0])) {
            engine.onCommand(timer);
        }
    }

    private void quote(final long rfqId, final int dealer, final long quoteId) {
        // Each line's quantity, so that the quote fits it (quantity matching EXACT): line 11 100, 13 300.
        long quantity = rfqId == 13L ? 300L : 100L;
        engine.onCommand(TestRfqCommand.quote(rfqId, dealer, quoteId, 99_000L, 100_000L, quantity, 1));
    }

    private List<String> methods() {
        return publisher.events().stream().map(e -> e.method() + ":" + e.rfqId()).toList();
    }

    @Test
    @DisplayName("invalid lines refuses only the refused line and opens the others in line order")
    void invalidLinesRefusesOnlyTheRefusedLineAndOpensTheOthersInLineOrder() {
        engine.onCommand(threeLines());

        assertThat(methods()).containsExactly(
                "RequestAccepted:11", "Invitation:11", "Invitation:11",
                "RequestRejected:12",
                "RequestAccepted:13", "Invitation:13");
        CapturedEvent refused = publisher.eventsByMethod("RequestRejected").get(0);
        assertThat(refused.status()).as("Exchange Closed").isEqualTo(2);
        assertThat(refused.instrumentId()).isEqualTo(CLOSED);
        assertThat(pool.available()).as("two lines open").isEqualTo(POOL - 2);
        assertThat(engine.latestRfqId()).as("the highest line's id, not the list's").isEqualTo(13L);
    }

    @Test
    @DisplayName("whole list refuses every line as one group and keeps no processor")
    void wholeListRefusesEveryLineAsOneGroupAndKeepsNoProcessor() {
        engine.setListSettings(new RfqListSettings(true, false, 0, -1));

        engine.onCommand(threeLines());

        assertThat(methods()).containsExactly(
                "RequestRejectedGroup:11", "RequestRejectedGroup:12", "RequestRejectedGroup:13");
        List<CapturedEvent> group = publisher.eventsByMethod("RequestRejectedGroup");
        for (int i = 0; i < group.size(); i++) {
            CapturedEvent e = group.get(i);
            assertThat(e.side()).as("index").isEqualTo(i);
            assertThat(e.quantity()).as("size").isEqualTo(3L);
            assertThat(e.status()).as("line 2's reason").isEqualTo(2);
            assertThat(e.text()).isEqualTo("Line 2: Instrument not available for RFQ: not in continuous trading");
        }
        assertThat(pool.available()).as("every processor released").isEqualTo(POOL);
    }

    @Test
    @DisplayName("whole list with every line valid opens them all")
    void wholeListWithEveryLineValidOpensThemAll() {
        engine.setListSettings(new RfqListSettings(true, false, 0, -1));

        engine.onCommand(twoOpenLines());

        assertThat(publisher.eventsByMethod("RequestAccepted")).extracting(CapturedEvent::rfqId)
                .containsExactly(11L, 13L);
        assertThat(pool.available()).isEqualTo(POOL - 2);
    }

    @Test
    @DisplayName("a line beyond the pool is refused as capacity exceeded")
    void aLineBeyondThePoolIsRefusedAsCapacityExceeded() {
        TestRfqCommand list = TestRfqCommand.quoteList(LIST, REQUESTER);
        for (int i = 0; i < POOL + 1; i++) {
            list.line(11L + i, 1_000 + i, 0, 100L);
        }

        engine.onCommand(list);

        List<CapturedEvent> refused = publisher.eventsByMethod("RequestRejected");
        assertThat(refused).hasSize(1);
        assertThat(refused.get(0).rfqId()).isEqualTo(11L + POOL);
        assertThat(refused.get(0).text()).isEqualTo("RFQ capacity exceeded");
        assertThat(pool.available()).isZero();
    }

    @Test
    @DisplayName("a capacity refusal under whole list releases every processor claimed")
    void aCapacityRefusalUnderWholeListReleasesEveryProcessorClaimed() {
        engine.setListSettings(new RfqListSettings(true, false, 0, -1));
        TestRfqCommand list = TestRfqCommand.quoteList(LIST, REQUESTER);
        for (int i = 0; i < POOL + 1; i++) {
            list.line(11L + i, 1_000 + i, 0, 100L);
        }

        engine.onCommand(list);

        assertThat(publisher.eventsByMethod("RequestRejectedGroup")).hasSize(POOL + 1)
                .allSatisfy(e -> assertThat(e.text()).isEqualTo("Line 5: RFQ capacity exceeded"));
        assertThat(pool.available()).isEqualTo(POOL);
    }

    @Test
    @DisplayName("a line with no eligible dealer is refused with its own reason")
    void aLineWithNoEligibleDealerIsRefusedWithItsOwnReason() {
        TestRfqCommand list = TestRfqCommand.quoteList(LIST, REQUESTER)
                .line(11L, TWO_DEALERS, 0, 100L)
                .line(13L, ONE_DEALER, 0, 300L);
        list.dealerId = DEALER; // the requester's own dealer id: never invited to its own RFQ
        engine.onCommand(list);

        CapturedEvent refused = publisher.eventsByMethod("RequestRejected").get(0);
        assertThat(refused.rfqId()).isEqualTo(13L);
        assertThat(refused.status()).as("No Market").isEqualTo(8);
        assertThat(refused.text()).isEqualTo("No eligible dealers for this instrument");
        assertThat(publisher.eventsByMethod("Invitation")).extracting(CapturedEvent::targetSessionId)
                .containsExactly(OTHER_DEALER);
    }

    @Test
    @DisplayName("whole list invitation sends each dealer one consecutive group in line order")
    void wholeListInvitationSendsEachDealerOneConsecutiveGroupInLineOrder() {
        engine.setListSettings(new RfqListSettings(false, true, 0, -1));

        engine.onCommand(twoOpenLines());

        assertThat(publisher.eventsByMethod("Invitation")).as("no invitation outside a group").isEmpty();
        List<String> sequence = publisher.events().stream()
                .map(e -> e.method() + ":" + e.targetSessionId() + ":" + e.rfqId() + ":" + e.text()).toList();
        assertThat(sequence).containsExactly(
                "RequestAccepted:" + REQUESTER + ":11:",
                "RequestAccepted:" + REQUESTER + ":13:",
                "InvitationGroup:" + DEALER + ":11:g=0/2",
                "InvitationGroup:" + DEALER + ":13:g=1/2",
                "InvitationGroup:" + OTHER_DEALER + ":11:g=0/1");
    }

    @Test
    @DisplayName("a line without expire time closes at the list window")
    void aLineWithoutExpireTimeClosesAtTheListWindow() {
        engine.setListSettings(new RfqListSettings(false, false, 10, -1));
        TestRfqCommand list = twoOpenLines();
        list.lines.get(1).expireTimeMs = START + 30_000L;

        engine.onCommand(list);
        timersFireAt(START + 9_999L);
        assertThat(publisher.eventsByMethod("RfqEnded")).isEmpty();
        timersFireAt(START + 10_000L);

        assertThat(publisher.eventsByMethod("RfqEnded")).extracting(CapturedEvent::rfqId).containsExactly(11L);
        timersFireAt(START + 30_000L);
        assertThat(publisher.eventsByMethod("RfqEnded")).extracting(CapturedEvent::rfqId).containsExactly(11L, 13L);
    }

    @Test
    @DisplayName("a line has the list selection timeout")
    void aLineHasTheListSelectionTimeout() {
        engine.setListSettings(new RfqListSettings(false, false, 10, 5));
        engine.onCommand(twoOpenLines());
        quote(11L, DEALER, 21L);

        timersFireAt(START + 10_000L);
        assertThat(publisher.eventsByMethod("RfqEnded")).extracting(CapturedEvent::rfqId)
                .as("line 13 had no quote").containsExactly(13L);
        timersFireAt(START + 14_999L);
        assertThat(publisher.eventsByMethod("RfqEnded")).hasSize(1);
        timersFireAt(START + 15_000L);

        assertThat(publisher.eventsByMethod("RfqEnded")).extracting(CapturedEvent::rfqId).containsExactly(13L, 11L);
        assertThat(publisher.eventsByMethod("RfqEnded").get(1).status()).as("Expired").isEqualTo(7);
    }

    @Test
    @DisplayName("cancel all naming the list withdraws the dealers quotes on every line")
    void cancelAllNamingTheListWithdrawsTheDealersQuotesOnEveryLine() {
        engine.onCommand(twoOpenLines());
        quote(11L, DEALER, 21L);
        quote(13L, DEALER, 23L);
        publisher.events().clear();

        TestRfqCommand cancel = new TestRfqCommand();
        cancel.commandType = 3;
        cancel.sessionId = DEALER;
        cancel.rfqId = LIST;
        engine.onCommand(cancel);

        assertThat(publisher.eventsByMethod("QuoteStatusUpdate"))
                .filteredOn(e -> e.targetSessionId() == DEALER)
                .extracting(CapturedEvent::quoteId, CapturedEvent::status)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(21L, 4), org.assertj.core.groups.Tuple.tuple(23L, 4));
    }

    @Test
    @DisplayName("a status request naming the list answers for its lines")
    void aStatusRequestNamingTheListAnswersForItsLines() {
        engine.onCommand(twoOpenLines());
        publisher.events().clear();

        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = REQUESTER;
        status.rfqId = LIST;
        status.requestRef = 7L;
        engine.onCommand(status);

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::rfqId)
                .containsExactlyInAnyOrder(11L, 13L);
    }

    @Test
    @DisplayName("a status request naming the list reports what a disconnect ended on its lines")
    void aStatusRequestNamingTheListReportsWhatADisconnectEndedOnItsLines() {
        // MR review: what a disconnect ended is kept by line, so the command naming the list carries
        // its lines' ids (as the session layer sends it) and the engine matches them.
        engine.setRememberedRfqs(16);
        TestRfqCommand open = twoOpenLines();
        open.participantId = 77;
        engine.onCommand(open);
        TestRfqCommand down = new TestRfqCommand();
        down.commandType = 7;
        down.sessionId = REQUESTER;
        down.participantId = 77;
        engine.onCommand(down);
        publisher.events().clear();

        TestRfqCommand status = TestRfqCommand.quoteList(LIST, 2)
                .line(11L, 0, 0, 0L)
                .line(13L, 0, 0, 0L);
        status.commandType = 10;
        status.participantId = 77;
        status.requestRef = 9L;
        engine.onCommand(status);

        assertThat(publisher.eventsByMethod("StatusReport")).extracting(CapturedEvent::rfqId, CapturedEvent::status)
                .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple(11L, 6),
                        org.assertj.core.groups.Tuple.tuple(13L, 6));
    }

    @Test
    @DisplayName("a pass of several lines passes each")
    void aPassOfSeveralLinesPassesEach() {
        engine.onCommand(twoOpenLines());
        quote(13L, DEALER, 23L);
        publisher.events().clear();

        TestRfqCommand pass = new TestRfqCommand();
        pass.commandType = 6;
        pass.sessionId = DEALER;
        pass.rfqId = LIST;
        pass.lines.add(TestRfqCommand.quoteRequest(11L, DEALER, TWO_DEALERS, 0, 0L));
        pass.lines.add(TestRfqCommand.quoteRequest(13L, DEALER, ONE_DEALER, 0, 0L));
        engine.onCommand(pass);

        assertThat(publisher.eventsByMethod("RfqEnded")).extracting(CapturedEvent::rfqId)
                .as("line 13's only dealer passed").containsExactly(13L);
        quote(11L, DEALER, 31L);
        assertThat(publisher.eventsByMethod("QuoteStatusUpdate")).last()
                .satisfies(e -> assertThat(e.status()).as("refused after its pass").isEqualTo(5));
    }

    @Test
    @DisplayName("a single request is decided as before")
    void aSingleRequestIsDecidedAsBefore() {
        engine.setListSettings(new RfqListSettings(true, true, 10, 5));

        engine.onCommand(TestRfqCommand.quoteRequest(5L, REQUESTER, TWO_DEALERS, 0, 100L));

        assertThat(methods()).containsExactly("RequestAccepted:5", "Invitation:5", "Invitation:5");
    }
}
