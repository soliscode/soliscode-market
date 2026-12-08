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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.VenueClock;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturedEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingRfqEventPublisher;
import com.soliscode.market.rfq.RfqEngineTestSupport.CapturingTransport;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;
import com.soliscode.market.rfq.strategy.BestPriceStrategy;
import com.soliscode.market.rfq.strategy.TimerWindowStrategy;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0379 (Feature 011 design "Lists", "Named dealers on a list"; Rule LS-6): a list names its
/// dealers as a whole, so a refusal that follows from the named firms alone (a firm the requester may
/// not ask, a line's maximum, minimum or Rule W-4) refuses every line as one group, whatever the
/// reject mode, "Line k" the line's place in the request; a refusal that depends on the line's
/// instrument's list or on who is logged on refuses that line only; an ask-all list decides by line.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineListDealersTest {

    private static final int REQUESTER = 1;
    private static final int REQUESTER_FIRM = 1;
    /// A requester firm whose relationships allow firm 2 only.
    private static final int RELATED_FIRM = 7;
    private static final int D2 = 20;
    private static final int D3 = 30;
    private static final int D5 = 50;
    private static final int ALL = 100;
    private static final int NO_FIVE = 101;
    private static final int MAX_TWO = 102;
    private static final int MIN_THREE = 103;
    private static final int FIRST_RESPONSE = 104;
    private static final int ALL_TOO = 105;
    private static final long LIST = 10L;
    private static final int POOL = 4;

    private final VenueClock clock = new VenueClock() {
        @Override public long millis() { return 1_800_000_000_000L; }
        @Override public double rate() { return 1.0d; }
        @Override public void onAdjust(final Runnable listener) { }
    };
    private final CapturingRfqEventPublisher publisher = new CapturingRfqEventPublisher();
    private final RfqProcessorPool pool = new RfqProcessorPool(POOL, 8, new QuoteTypeEnforcer(false, 1));
    private final TestRfqEngine engine = engine();

    private TestRfqEngine engine() {
        int[] every = {D2, D3, D5};
        Map<Integer, int[]> lists = new HashMap<>();
        for (final int instrument : new int[] {ALL, MAX_TWO, MIN_THREE, FIRST_RESPONSE, ALL_TOO}) {
            lists.put(instrument, every);
        }
        lists.put(NO_FIVE, new int[] {D2, D3});
        RfqTimerCommandPublisher timers = new RfqTimerCommandPublisher(new CapturingTransport());
        TestRfqEngine e = new TestRfqEngine(pool, new RfqCommandConsumer(new MpscArrayQueue<>(16)),
                publisher, new TimerWindowStrategy(60, null, clock), new BestPriceStrategy(),
                new DealerRouter(lists, every), RfqTradeReporter.none(), null, timers,
                new QuoteTypeEnforcer(false, 1), POOL, true, false, 0, 0, 0, 0, 120, clock);
        e.setDealerPolicy(new Policy());
        return e;
    }

    /// A list of the requester's on `instruments`, every line naming `firms`.
    private static TestRfqCommand list(final int firm, final int[] instruments, final int... firms) {
        TestRfqCommand list = TestRfqCommand.quoteList(LIST, REQUESTER);
        list.firmId = firm;
        for (int i = 0; i < instruments.length; i++) {
            list.line(11L + i, instruments[i], 0, 100L);
            list.lines.get(i).namedDealers = firms;
        }
        return list;
    }

    private List<Integer> invitedTo(final long rfqId) {
        return publisher.eventsByMethod("Invitation").stream().filter(e -> e.rfqId() == rfqId)
                .map(CapturedEvent::targetSessionId).toList();
    }

    private void assertListRefused(final int lines, final int reason, final String text) {
        assertThat(publisher.eventsByMethod("RequestAccepted")).isEmpty();
        assertThat(publisher.eventsByMethod("Invitation")).isEmpty();
        assertThat(publisher.eventsByMethod("RequestRejectedGroup")).hasSize(lines).allSatisfy(e -> {
            assertThat(e.status()).isEqualTo(reason);
            assertThat(e.text()).isEqualTo(text);
        });
        assertThat(pool.available()).as("every processor released").isEqualTo(POOL);
    }

    @Test
    @DisplayName("a list naming two of three firms invites only their dealers to every line")
    void aListNamingTwoOfThreeFirmsInvitesOnlyTheirDealersToEveryLine() {
        engine.onCommand(list(REQUESTER_FIRM, new int[] {ALL, ALL_TOO, NO_FIVE}, 2, 3));

        for (long line = 11L; line <= 13L; line++) {
            assertThat(invitedTo(line)).as("line %d", line).containsExactlyInAnyOrder(D2, D3);
        }
        assertThat(publisher.eventsByMethod("RequestRejected")).isEmpty();
    }

    @Test
    @DisplayName("a firm outside the relationships refuses the list under invalid lines")
    void aFirmOutsideTheRelationshipsRefusesTheListUnderInvalidLines() {
        engine.onCommand(list(RELATED_FIRM, new int[] {ALL, ALL_TOO}, 2, 3));

        assertListRefused(2, RfqEventPublisher.REJECT_NOT_AUTHORIZED, "Line 1: Dealer firm 3 may not be asked");
    }

    @Test
    @DisplayName("the requesters own firm refuses the list")
    void theRequestersOwnFirmRefusesTheList() {
        engine.onCommand(list(3, new int[] {ALL, ALL_TOO}, 2, 3));

        assertListRefused(2, RfqEventPublisher.REJECT_NOT_AUTHORIZED, "Line 1: Dealer firm 3 may not be asked");
    }

    @Test
    @DisplayName("a lines maximum refuses the list")
    void aLinesMaximumRefusesTheList() {
        engine.onCommand(list(REQUESTER_FIRM, new int[] {ALL, MAX_TWO}, 2, 3, 5));

        assertListRefused(2, RfqEventPublisher.REJECT_NO_MARKET,
                "Line 2: More dealers named (3) than this instrument's maximum (2)");
    }

    @Test
    @DisplayName("a lines minimum refuses the list")
    void aLinesMinimumRefusesTheList() {
        engine.onCommand(list(REQUESTER_FIRM, new int[] {ALL, MIN_THREE}, 2, 3));

        assertListRefused(2, RfqEventPublisher.REJECT_NO_MARKET,
                "Line 2: Fewer dealers than this instrument's minimum (3): 2 can be asked");
    }

    @Test
    @DisplayName("rule w-4 on one line refuses the list numbered by the request")
    void ruleW4OnOneLineRefusesTheListNumberedByTheRequest() {
        TestRfqCommand list = list(REQUESTER_FIRM, new int[] {ALL, FIRST_RESPONSE}, 2, 3);
        // The session layer refused the request's line 1: the command's lines are its 2 and 3.
        list.lines.get(0).lineNumber = 2;
        list.lines.get(1).lineNumber = 3;

        engine.onCommand(list);

        assertListRefused(2, RfqEventPublisher.REJECT_OTHER,
                "Line 3: FIRST_RESPONSE window type requires a single-dealer RFQ");
    }

    @Test
    @DisplayName("a firm not on one lines instrument list refuses that line only")
    void aFirmNotOnOneLinesInstrumentListRefusesThatLineOnly() {
        engine.onCommand(list(REQUESTER_FIRM, new int[] {ALL, NO_FIVE}, 2, 5));

        assertThat(invitedTo(11L)).containsExactlyInAnyOrder(D2, D5);
        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement().satisfies(e -> {
            assertThat(e.rfqId()).isEqualTo(12L);
            assertThat(e.status()).isEqualTo(RfqEventPublisher.REJECT_NOT_AUTHORIZED);
            assertThat(e.text()).isEqualTo("Dealer firm 5 may not be asked");
        });
        assertThat(publisher.eventsByMethod("RequestRejectedGroup")).isEmpty();
    }

    @Test
    @DisplayName("a requester side refusal comes before an unlisted firm on any line")
    void aRequesterSideRefusalComesBeforeAnUnlistedFirmOnAnyLine() {
        // Firm 5 is both outside firm 7's relationships and not on line 1's list: checked against the
        // instrument's list first, line 1 alone would be refused, and "Line 2" would name the list's.
        engine.onCommand(list(RELATED_FIRM, new int[] {NO_FIVE, ALL}, 2, 5, 3));

        assertListRefused(2, RfqEventPublisher.REJECT_NOT_AUTHORIZED, "Line 1: Dealer firm 5 may not be asked");
    }

    @Test
    @DisplayName("a named firms dealer logged off refuses only the lines it leaves short")
    void aNamedFirmsDealerLoggedOffRefusesOnlyTheLinesItLeavesShort() {
        engine.setTrackDealerSessions(true);
        for (final int dealer : new int[] {D2, D3}) {
            TestRfqCommand up = new TestRfqCommand();
            up.commandType = 8;
            up.sessionId = dealer;
            up.dealerId = dealer;
            engine.onCommand(up);
        }

        engine.onCommand(list(REQUESTER_FIRM, new int[] {ALL, MIN_THREE}, 2, 3, 5));

        assertThat(invitedTo(11L)).containsExactlyInAnyOrder(D2, D3);
        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement().satisfies(e -> {
            assertThat(e.rfqId()).isEqualTo(12L);
            assertThat(e.text()).isEqualTo("Fewer dealers than this instrument's minimum (3): 2 can be asked");
        });
        assertThat(publisher.eventsByMethod("RequestRejectedGroup")).isEmpty();
    }

    @Test
    @DisplayName("an ask all list still decides by line")
    void anAskAllListStillDecidesByLine() {
        engine.onCommand(list(REQUESTER_FIRM, new int[] {ALL, FIRST_RESPONSE}));

        assertThat(invitedTo(11L)).containsExactlyInAnyOrder(D2, D3, D5);
        assertThat(publisher.eventsByMethod("RequestRejected")).singleElement().satisfies(e -> {
            assertThat(e.rfqId()).isEqualTo(12L);
            assertThat(e.text()).isEqualTo("FIRST_RESPONSE window type requires a single-dealer RFQ");
        });
        assertThat(publisher.eventsByMethod("RequestRejectedGroup")).isEmpty();
    }

    /// Firms 2, 3 and 5 deal (D2, D3, D5); firm 7 may ask firm 2 only; per-instrument bounds.
    private static final class Policy implements DealerPolicy {
        private static final Map<Integer, Integer> FIRMS = Map.of(D2, 2, D3, 3, D5, 5);

        @Override public int firmOf(final int dealerId) {
            return FIRMS.getOrDefault(dealerId, NO_FIRM);
        }

        @Override public boolean isDealerFirm(final int firmId) {
            return Set.of(2, 3, 5).contains(firmId);
        }

        @Override public boolean mayAsk(final int requesterFirmId, final int dealerFirmId) {
            return requesterFirmId != RELATED_FIRM || dealerFirmId == 2;
        }

        @Override public int minDealers(final int instrumentId) {
            return instrumentId == MIN_THREE ? 3 : 1;
        }

        @Override public int maxDealers(final int instrumentId) {
            return instrumentId == MAX_TWO ? 2 : 8;
        }

        @Override public boolean singleDealerWindow(final int instrumentId) {
            return instrumentId == FIRST_RESPONSE;
        }
    }
}
