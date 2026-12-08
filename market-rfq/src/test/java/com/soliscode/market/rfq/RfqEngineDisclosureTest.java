/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jctools.queues.MpscArrayQueue;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqDisclosure;
import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/// T-0313 (RQ-13, Feature 011 design "Disclosure models"): which events name the other side under each
/// model, by the counterparty's participant id, and the refusals the models add: an anonymous request
/// reaching fewer dealer firms than its minimum, and a list whose lines have different models.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineDisclosureTest {

    private static final int REQUESTER = 1;
    private static final int REQUESTER_FIRM = 1;
    private static final int REQUESTER_PARTICIPANT = 900;
    private static final int D2 = 20;
    private static final int D3 = 30;
    private static final int D5 = 50;
    private static final int FULL = 200;
    private static final int POST = 201;
    private static final int ANON = 202;
    /// Anonymous, at least 3 dealer firms.
    private static final int ANON_MIN3 = 203;
    /// Anonymous, at least 3 dealer firms, two dealers listed.
    private static final int ANON_MIN3_TWO = 204;
    /// Post-trade, a minimum of 3 that does not apply, two dealers listed.
    private static final int POST_MIN3_TWO = 205;
    private static final int FULL_TOO = 206;
    private static final int POOL = 4;

    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return 1_800_000_000_000L; }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final RfqProcessorPool pool = new RfqProcessorPool(POOL, 8, new QuoteTypeEnforcer(false, 1));
    private final Policy policy = new Policy();
    private final TestRfqEngine engine = engine();

    private TestRfqEngine engine() {
        int[] every = {D2, D3, D5};
        Map<Integer, int[]> lists = new HashMap<>();
        for (final int instrument : new int[] {FULL, POST, ANON, ANON_MIN3, FULL_TOO}) {
            lists.put(instrument, every);
        }
        lists.put(ANON_MIN3_TWO, new int[] {D2, D3});
        lists.put(POST_MIN3_TWO, new int[] {D2, D3});
        RfqTimerCommandPublisher timers = new RfqTimerCommandPublisher(new CapturingTransport());
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(60, null, clock), new BestPriceStrategy(),
                new DealerRouter(lists, every), RfqTradeReporter.none(), null, timers,
                new QuoteTypeEnforcer(false, 1), POOL, true, false, 0, 0, 0, 0, 120, clock);
        e.setDealerPolicy(policy);
        // ADR 065: the participants the tests name are their logons' from the start.
        e.declare(REQUESTER, REQUESTER_PARTICIPANT);
        for (final int dealer : new int[] {D2, D3, D5}) {
            e.declare(dealer, participantOf(dealer));
        }
        return e;
    }

    private static TestRfqCommand request(final long rfqId, final int instrument, final int... named) {
        TestRfqCommand request = TestRfqCommand.quoteRequest(rfqId, REQUESTER, instrument, 0, 100L);
        request.firmId = REQUESTER_FIRM;
        request.participantId = REQUESTER_PARTICIPANT;
        request.namedDealers = named;
        return request;
    }

    /// The dealer's quote, its participant id 900 + its firm.
    private static TestRfqCommand quote(final long rfqId, final int dealer, final long quoteId) {
        TestRfqCommand quote = TestRfqCommand.quote(rfqId, dealer, quoteId, 0L, 1_000L, 100L, 1);
        quote.dealerId = dealer;
        quote.participantId = participantOf(dealer);
        return quote;
    }

    private static int participantOf(final int dealer) {
        return 900 + dealer / 10;
    }

    private static TestRfqCommand hit(final long rfqId, final long quoteId) {
        TestRfqCommand hit = TestRfqCommand.hitLift(rfqId, REQUESTER, quoteId);
        hit.participantId = REQUESTER_PARTICIPANT;
        return hit;
    }

    /// Opens an RFQ on `instrument`, D2 quotes and the requester hits it.
    private void trade(final long rfqId, final int instrument) {
        engine.onCommand(request(rfqId, instrument));
        engine.onCommand(quote(rfqId, D2, 1L));
        engine.onCommand(hit(rfqId, 1L));
    }

    private List<CapturedEvent> events(final String method) {
        return publisher.eventsByMethod(method);
    }

    private CapturedEvent fillOf(final int target) {
        return events("TradeExecuted").stream().filter(e -> e.targetSessionId() == target).findFirst()
                .orElseThrow();
    }

    @Test
    @DisplayName("full disclosure names each side to the other while quoting and on the fill")
    void fullDisclosureNamesEachSideToTheOtherWhileQuotingAndOnTheFill() {
        trade(11L, FULL);

        assertThat(events("Invitation")).hasSize(3)
                .allSatisfy(e -> assertThat(e.counterpartyId()).isEqualTo(REQUESTER_PARTICIPANT));
        assertThat(events("QuotePresented")).singleElement()
                .satisfies(e -> assertThat(e.counterpartyId()).isEqualTo(participantOf(D2)));
        assertThat(fillOf(REQUESTER).counterpartyId()).isEqualTo(participantOf(D2));
        assertThat(fillOf(D2).counterpartyId()).isEqualTo(REQUESTER_PARTICIPANT);
    }

    @Test
    @DisplayName("post trade names no one while quoting and each side on the fill")
    void postTradeNamesNoOneWhileQuotingAndEachSideOnTheFill() {
        trade(11L, POST);

        assertThat(events("Invitation")).hasSize(3).allSatisfy(e -> assertThat(e.counterpartyId()).isZero());
        assertThat(events("QuotePresented")).singleElement()
                .satisfies(e -> assertThat(e.counterpartyId()).isZero());
        assertThat(fillOf(REQUESTER).counterpartyId()).isEqualTo(participantOf(D2));
        assertThat(fillOf(D2).counterpartyId()).isEqualTo(REQUESTER_PARTICIPANT);
    }

    @Test
    @DisplayName("anonymous names no one on any event")
    void anonymousNamesNoOneOnAnyEvent() {
        trade(11L, ANON);

        assertThat(publisher.events()).isNotEmpty().allSatisfy(e -> assertThat(e.counterpartyId()).isZero());
    }

    @Test
    @DisplayName("under full disclosure only the invitation the quote the status answers and the fills name anyone")
    void underFullDisclosureOnlyTheInvitationTheQuoteTheStatusAnswersAndTheFillsNameAnyone() {
        engine.onCommand(request(11L, FULL));
        engine.onCommand(quote(11L, D2, 1L));
        engine.onCommand(quote(11L, D3, 2L));
        engine.onCommand(status(REQUESTER, 0));
        engine.onCommand(status(D3, D3));
        engine.onCommand(hit(11L, 1L));

        Set<String> naming = Set.of("Invitation", "QuotePresented", "StatusReport", "TradeExecuted");
        assertThat(publisher.events()).filteredOn(e -> !naming.contains(e.method()))
                .isNotEmpty()
                .allSatisfy(e -> assertThat(e.counterpartyId()).as(e.method()).isZero());
        // The requester's answer restates each quote with its dealer, after the RFQ's own status.
        assertThat(events("StatusReport")).filteredOn(e -> e.targetSessionId() == REQUESTER)
                .extracting(CapturedEvent::quoteId, CapturedEvent::counterpartyId)
                .containsExactlyInAnyOrder(
                        tuple(0L, 0),
                        tuple(1L, participantOf(D2)),
                        tuple(2L, participantOf(D3)));
        // The dealer's answer restates the request with the requester, its own quote with no one.
        assertThat(events("StatusReport")).filteredOn(e -> e.targetSessionId() == D3)
                .extracting(CapturedEvent::quoteId, CapturedEvent::counterpartyId)
                .containsExactlyInAnyOrder(
                        tuple(0L, REQUESTER_PARTICIPANT),
                        tuple(2L, 0));
    }

    private static TestRfqCommand status(final int session, final int dealer) {
        TestRfqCommand status = new TestRfqCommand();
        status.commandType = 10;
        status.sessionId = session;
        status.dealerId = dealer;
        status.rfqId = 11L;
        status.requestRef = 7L;
        return status;
    }

    @Test
    @DisplayName("an anonymous request reaching fewer firms than its minimum is refused 8")
    void anAnonymousRequestReachingFewerFirmsThanItsMinimumIsRefused8() {
        engine.onCommand(request(11L, ANON_MIN3_TWO));

        assertThat(events("RequestRejected")).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(RfqEventPublisher.REJECT_NO_MARKET);
            assertThat(e.text()).isEqualTo("Too few dealers for an anonymous request: 2 can be asked, at least 3 are"
                    + " needed");
        });
        assertThat(events("Invitation")).isEmpty();
    }

    @Test
    @DisplayName("an anonymous request reaching its minimum opens")
    void anAnonymousRequestReachingItsMinimumOpens() {
        engine.onCommand(request(11L, ANON_MIN3));

        assertThat(events("RequestRejected")).isEmpty();
        assertThat(events("Invitation")).hasSize(3);
    }

    @Test
    @DisplayName("an anonymous request naming fewer firms than its minimum is refused")
    void anAnonymousRequestNamingFewerFirmsThanItsMinimumIsRefused() {
        engine.onCommand(request(11L, ANON_MIN3, 2, 3));

        assertThat(events("RequestRejected")).singleElement().satisfies(e -> assertThat(e.text())
                .isEqualTo("Too few dealers for an anonymous request: 2 can be asked, at least 3 are needed"));
    }

    @Test
    @DisplayName("the anonymous minimum does not apply under post trade")
    void theAnonymousMinimumDoesNotApplyUnderPostTrade() {
        engine.onCommand(request(11L, POST_MIN3_TWO));

        assertThat(events("RequestRejected")).isEmpty();
        assertThat(events("Invitation")).hasSize(2);
    }

    @Test
    @DisplayName("an anonymous list naming too few firms is refused as a whole")
    void anAnonymousListNamingTooFewFirmsIsRefusedAsAWhole() {
        engine.onCommand(list(new int[] {ANON, ANON_MIN3}, 2, 3));

        assertThat(events("RequestRejectedGroup")).hasSize(2).allSatisfy(e -> assertThat(e.text())
                .isEqualTo("Line 2: Too few dealers for an anonymous request: 2 can be asked, at least 3 are needed"));
        assertThat(pool.available()).isEqualTo(POOL);
    }

    @Test
    @DisplayName("an anonymous line short of listed dealers is refused alone")
    void anAnonymousLineShortOfListedDealersIsRefusedAlone() {
        engine.onCommand(list(new int[] {ANON, ANON_MIN3_TWO}));

        assertThat(events("RequestRejectedGroup")).isEmpty();
        assertThat(events("RequestRejected")).singleElement().satisfies(e -> assertThat(e.rfqId()).isEqualTo(12L));
        assertThat(events("Invitation")).filteredOn(e -> e.rfqId() == 11L).hasSize(3);
    }

    @Test
    @DisplayName("a list whose lines have different models is refused as a whole 99")
    void aListWhoseLinesHaveDifferentModelsIsRefusedAsAWhole99() {
        engine.onCommand(list(new int[] {FULL, FULL_TOO, POST}));

        assertThat(events("RequestAccepted")).isEmpty();
        assertThat(events("RequestRejectedGroup")).hasSize(3).allSatisfy(e -> {
            assertThat(e.status()).isEqualTo(RfqEventPublisher.REJECT_OTHER);
            assertThat(e.text()).isEqualTo("Line 3: lines 1 and 3 have different disclosure models");
        });
        assertThat(pool.available()).isEqualTo(POOL);
    }

    @Test
    @DisplayName("a list of one model invites with the requester named on every line")
    void aListOfOneModelInvitesWithTheRequesterNamedOnEveryLine() {
        engine.onCommand(list(new int[] {FULL, FULL_TOO}));

        assertThat(events("Invitation")).hasSize(6)
                .allSatisfy(e -> assertThat(e.counterpartyId()).isEqualTo(REQUESTER_PARTICIPANT));
    }

    @Test
    @DisplayName("an rfq keeps the model it opened under")
    void anRfqKeepsTheModelItOpenedUnder() {
        engine.onCommand(request(11L, FULL));
        policy.override = RfqDisclosure.ANONYMOUS;
        engine.onCommand(quote(11L, D2, 1L));
        engine.onCommand(hit(11L, 1L));

        assertThat(fillOf(REQUESTER).counterpartyId()).isEqualTo(participantOf(D2));
    }

    /// MR review: the mixed-models check compares the models the lines' processors kept, so a change of
    /// the setting between a line's `prepare` and the check can't let a mixed list open.
    @Test
    @DisplayName("a list is compared on the models its lines opened under")
    void aListIsComparedOnTheModelsItsLinesOpenedUnder() {
        policy.fullTooChanges = true;

        engine.onCommand(list(new int[] {ANON, FULL_TOO}));

        assertThat(events("RequestAccepted")).isEmpty();
        assertThat(events("RequestRejectedGroup")).hasSize(2).allSatisfy(e -> assertThat(e.text())
                .isEqualTo("Line 2: lines 1 and 2 have different disclosure models"));
        assertThat(pool.available()).isEqualTo(POOL);
    }

    /// MR review: a dealer whose session went down with its quote left live (`rfq-cancel-on-disconnect`
    /// off) is still named on the requester's fill: ADR 065, its participant is its CompID's number.
    @Test
    @DisplayName("a dealer whose session went down is still named on the fill")
    void aDealerWhoseSessionWentDownIsStillNamedOnTheFill() {
        engine.onCommand(request(11L, FULL));
        engine.onCommand(quote(11L, D2, 1L));
        TestRfqCommand down = new TestRfqCommand();
        down.commandType = 7;
        down.sessionId = 77;
        down.dealerId = D2;
        down.participantId = participantOf(D2);
        engine.onCommand(down);
        engine.onCommand(hit(11L, 1L));

        assertThat(fillOf(REQUESTER).counterpartyId()).isEqualTo(participantOf(D2));
        // ADR 065: the dealer has no live session; its fill goes to its participant (no session target).
        assertThat(fillOf(0).counterpartyId()).isEqualTo(REQUESTER_PARTICIPANT);
    }

    private static TestRfqCommand list(final int[] instruments, final int... firms) {
        TestRfqCommand list = TestRfqCommand.quoteList(10L, REQUESTER);
        list.firmId = REQUESTER_FIRM;
        list.participantId = REQUESTER_PARTICIPANT;
        for (int i = 0; i < instruments.length; i++) {
            list.line(11L + i, instruments[i], 0, 100L);
            list.lines.get(i).namedDealers = firms;
        }
        return list;
    }

    private static final class Policy implements DealerPolicy {
        private static final Map<Integer, Integer> FIRMS = Map.of(D2, 2, D3, 3, D5, 5);
        private @Nullable RfqDisclosure override;
        /// FULL_TOO answers FULL_DISCLOSURE once, then ANONYMOUS: a change of the setting mid-list.
        private boolean fullTooChanges;
        private int fullTooAsked;

        @Override public int firmOf(final int dealerId) {
            return FIRMS.getOrDefault(dealerId, NO_FIRM);
        }

        @Override public boolean isDealerFirm(final int firmId) {
            return Set.of(2, 3, 5).contains(firmId);
        }

        @Override public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
            return true;
        }

        @Override public int minDealers(final int instrumentId) {
            return 1;
        }

        @Override public int maxDealers(final int instrumentId) {
            return 8;
        }

        @Override public boolean singleDealerWindow(final int instrumentId) {
            return false;
        }

        @Override public RfqDisclosure disclosure(final int instrumentId) {
            if (override != null) {
                return override;
            }
            if (fullTooChanges && instrumentId == FULL_TOO && fullTooAsked++ > 0) {
                return RfqDisclosure.ANONYMOUS;
            }
            return switch (instrumentId) {
                case FULL, FULL_TOO -> RfqDisclosure.FULL_DISCLOSURE;
                case POST, POST_MIN3_TWO -> RfqDisclosure.POST_TRADE;
                default -> RfqDisclosure.ANONYMOUS;
            };
        }

        @Override public int anonymousMinDealers(final int instrumentId) {
            return instrumentId == ANON_MIN3 || instrumentId == ANON_MIN3_TWO || instrumentId == POST_MIN3_TWO
                    ? 3 : 1;
        }
    }
}
