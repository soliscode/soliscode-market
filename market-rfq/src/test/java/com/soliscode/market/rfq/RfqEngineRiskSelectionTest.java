/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.api.RfqRunSettings;

import static com.soliscode.market.rfq.RiskFixture.DEALER_A;
import static com.soliscode.market.rfq.RiskFixture.DEALER_B;
import static com.soliscode.market.rfq.RiskFixture.DEALER_C;
import static com.soliscode.market.rfq.RiskFixture.REQUESTER;
import static com.soliscode.market.rfq.RiskFixture.START;
import static com.soliscode.market.rfq.RiskFixture.WINDOW_MS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/// ADR 065 (T-0310, section 6): AUTO_BEST tries its candidates one check at a time, sweeping the quotes expired
/// at each answer's logged time before the next; an instrument halted while a candidate is pending leaves no
/// next one. The day's cut waits for the selections under way at it (a trade selected before the cut is
/// journaled before its marker), and a selection that starts while the cut is held is asked only when the
/// marker is written. Every scenario replays to the same events and state.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineRiskSelectionTest {

    private static final long DATE = 20_261_207L;
    private static final long OFFER_A = 100_000L;
    private static final long OFFER_B = 101_000L;
    private static final long OFFER_C = 102_000L;
    private static final String LIMIT = "Position limit exceeded";

    private RiskFixture f = new RiskFixture(RfqRunSettings.EXECUTION_AUTO_BEST);

    @AfterEach
    void replaysToTheSameEventsAndState() {
        f.assertReplayEqual();
    }

    private void explicit() {
        f = new RiskFixture(RfqRunSettings.EXECUTION_EXPLICIT);
    }

    /// RFQ 1 with quotes 1 (A, best), 2 (B, valid until `validUntilB`) and 3 (C), quoting closed at the window's
    /// end, `riskAt` before the end: the best candidate's check pending.
    private long autoBestPending(final long validUntilB) {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.quote(DEALER_B, 1L, OFFER_B, validUntilB, 0);
        f.quote(DEALER_C, 1L, OFFER_C);
        f.fireTimers(START + WINDOW_MS);
        return f.lastCheckId();
    }

    private List<RfqEvent> fills() {
        return f.of(RfqEvent.TRADE_EXECUTED);
    }

    // --- AUTO_BEST ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("auto best asks of the best quote and on a refusal of the next after sweeping the expired")
    void autoBestAsksOfTheBestQuoteAndOnARefusalOfTheNextAfterSweepingTheExpired() {
        long first = autoBestPending(START + WINDOW_MS + 1_000L);
        assertThat(f.lastCheck().quoteId()).isEqualTo(1L);
        assertThat(fills()).isEmpty();

        f.now.set(START + WINDOW_MS + 1_500L); // B's quote has passed its ValidUntilTime
        f.refuse(first, RfqCommand.RISK_DEALER_LIMIT, RfqRiskCheck.DEALER_LIMIT_TEXT);

        assertThat(f.of(RfqEvent.QUOTE_EXPIRED)).extracting(RfqEvent::quoteId).contains(2L);
        RfqEvent second = f.lastCheck();
        assertThat(second.quoteId()).isEqualTo(3L);
        assertThat(second.checkId()).isEqualTo((f.log.lastSeqNo() << 16) | 1L);
        f.pass(second.checkId());
        assertThat(fills()).extracting(RfqEvent::targetSessionId, RfqEvent::price)
                .containsExactly(tuple(REQUESTER, OFFER_C), tuple(DEALER_C, OFFER_C));
    }

    @Test
    @DisplayName("auto best with every candidate refused ends with the requesters reason")
    void autoBestWithEveryCandidateRefusedEndsWithTheRequestersReason() {
        long first = autoBestPending(0L);
        f.refuse(first, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);
        f.refuse(f.lastCheckId(), RfqCommand.RISK_DEALER_BLOCKED, "");
        f.fireTimers(START + WINDOW_MS + RfqEngine.DEFAULT_RISK_ANSWER_TIMEOUT_MS + 1); // the third times out

        assertThat(fills()).isEmpty();
        assertThat(f.of(RfqEvent.RISK_CHECK)).hasSize(3);
        assertThat(f.of(RfqEvent.RFQ_ENDED)).first().satisfies(e -> assertThat(e.text())
                .isEqualTo(RfqProcessor.NO_QUOTE_WITHIN_LIMITS + ": " + LIMIT));
    }

    @Test
    @DisplayName("auto best stops at a requester that cannot trade")
    void autoBestStopsAtARequesterThatCannotTrade() {
        long first = autoBestPending(0L);

        f.refuse(first, RfqCommand.RISK_REQUESTER_BLOCKED, "Kill switch active");

        assertThat(f.of(RfqEvent.RISK_CHECK)).hasSize(1);
        assertThat(f.of(RfqEvent.RFQ_ENDED)).first().satisfies(e -> assertThat(e.text())
                .isEqualTo(RfqProcessor.NO_QUOTE_WITHIN_LIMITS + ": Kill switch active"));
    }

    @Test
    @DisplayName("an instrument halted while a candidate is pending then a refusal leaves no next candidate")
    void anInstrumentHaltedWhileACandidateIsPendingThenARefusalLeavesNoNextCandidate() {
        long first = autoBestPending(0L);
        f.instrumentClosed(true);

        f.refuse(first, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(f.of(RfqEvent.RISK_CHECK)).hasSize(1);
        assertThat(f.of(RfqEvent.RFQ_ENDED)).first()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Instrument halted"));
        assertThat(f.engine.processorOf(1L)).isNull();
    }

    @Test
    @DisplayName("a blocked dealers answer while halted withdraws its quotes and leaves no next candidate")
    void aBlockedDealersAnswerWhileHaltedWithdrawsItsQuotesAndLeavesNoNextCandidate() {
        long first = autoBestPending(0L);
        f.instrumentClosed(true);

        f.answer(first, RfqCommand.RISK_DEALER_BLOCKED, "", RfqCommand.BLOCKED_SCOPE_PARTICIPANT, RiskFixture.P_A);

        assertThat(f.of(RfqEvent.RISK_CHECK)).hasSize(1);
        assertThat(f.of(RfqEvent.RFQ_ENDED)).first()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Instrument halted"));
    }

    // --- the day's cut ------------------------------------------------------------------------------------

    @Test
    @DisplayName("a cut with no selection under way is journaled at once")
    void aCutWithNoSelectionUnderWayIsJournaledAtOnce() {
        f.logons();
        f.request();

        f.eodCut(DATE);

        assertThat(f.of(RfqEvent.EOD_CUT)).singleElement().satisfies(e -> assertThat(e.price()).isEqualTo(DATE));
        assertThat(f.engine.cutHeld()).isFalse();
    }

    @Test
    @DisplayName("an acceptance then the cut then a pass journals the legs before the marker")
    void anAcceptanceThenTheCutThenAPassJournalsTheLegsBeforeTheMarker() {
        explicit();
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.hit(1L, 1L);
        long checkId = f.lastCheckId();

        f.eodCut(DATE);
        assertThat(f.of(RfqEvent.EOD_CUT)).isEmpty();
        assertThat(f.engine.cutHeld()).isTrue();
        int before = f.size();
        f.pass(checkId);

        List<Integer> types = f.typesAfter(before);
        assertThat(types.lastIndexOf(RfqEvent.TRADE_EXECUTED)).isLessThan(types.indexOf(RfqEvent.EOD_CUT));
        assertThat(types.indexOf(RfqEvent.RISK_RESOLVED)).isLessThan(types.indexOf(RfqEvent.EOD_CUT));
        assertThat(f.engine.cutHeld()).isFalse();
    }

    @Test
    @DisplayName("an auto best search across the cut first refused then passed journals its legs before the marker")
    void anAutoBestSearchAcrossTheCutFirstRefusedThenPassedJournalsItsLegsBeforeTheMarker() {
        long first = autoBestPending(0L);
        f.eodCut(DATE);

        f.refuse(first, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);
        assertThat(f.of(RfqEvent.RISK_CHECK)).as("the search asks again at once").hasSize(2);
        assertThat(f.of(RfqEvent.EOD_CUT)).isEmpty();
        int before = f.size();
        f.pass(f.lastCheckId());

        List<Integer> types = f.typesAfter(before);
        assertThat(types.lastIndexOf(RfqEvent.TRADE_EXECUTED)).isLessThan(types.indexOf(RfqEvent.EOD_CUT));
        assertThat(fills()).allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_B));
    }

    @Test
    @DisplayName("cut held a hit on another rfq and a cancel of its quote then the marker then a pass the cancel after")
    void cutHeldAHitOnAnotherRfqAndACancelOfItsQuoteThenTheMarkerThenAPassTheCancelAfter() {
        explicit();
        f.logons();
        f.request();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.quote(DEALER_B, 2L, OFFER_B);
        f.hit(1L, 1L);
        long first = f.lastCheckId();
        f.eodCut(DATE);

        f.hit(2L, 2L);
        assertThat(f.of(RfqEvent.RISK_CHECK)).as("asked only at the marker").hasSize(1);
        f.cancel(DEALER_B, 2L, 2L);
        int before = f.size();
        f.pass(first);

        List<Integer> types = f.typesAfter(before);
        assertThat(types).containsSubsequence(RfqEvent.TRADE_EXECUTED, RfqEvent.RISK_RESOLVED, RfqEvent.EOD_CUT,
                RfqEvent.RISK_CHECK);
        RfqEvent second = f.lastCheck();
        assertThat(second.rfqId()).isEqualTo(2L);
        assertThat(second.checkId()).isEqualTo((f.log.lastSeqNo() << 16) | 1L);

        f.pass(second.checkId());
        assertThat(fills()).filteredOn(e -> e.rfqId() == 2L).hasSize(2);
        RfqEvent answered = f.of(RfqEvent.QUOTE_STATUS).stream().filter(e -> e.targetSessionId() == DEALER_B)
                .toList().getLast();
        assertThat(answered.status()).as("the cancel answered after the trade").isEqualTo(9);
    }

    @Test
    @DisplayName("checks deferred behind the cut are asked at the marker each with its own id in that command")
    void checksDeferredBehindTheCutAreAskedAtTheMarkerEachWithItsOwnIdInThatCommand() {
        explicit();
        f.logons();
        f.request();
        f.request();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.quote(DEALER_A, 2L, OFFER_A);
        f.quote(DEALER_A, 3L, OFFER_A);
        f.hit(1L, 1L);
        long first = f.lastCheckId();
        f.eodCut(DATE);
        f.eodCut(DATE + 1);
        f.hit(2L, 2L);
        f.hit(3L, 3L);

        f.refuse(first, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        long seq = f.log.lastSeqNo();
        assertThat(f.of(RfqEvent.EOD_CUT)).extracting(RfqEvent::price).containsExactly(DATE, DATE + 1);
        assertThat(f.of(RfqEvent.RISK_CHECK)).extracting(RfqEvent::rfqId, RfqEvent::checkId)
                .containsExactly(tuple(1L, first), tuple(2L, (seq << 16) | 1L), tuple(3L, (seq << 16) | 2L));
    }

    @Test
    @DisplayName("ADR 067: each cut's marker carries its own venue command id, at once or when the held cut ends")
    void eachCutsMarkerCarriesItsOwnVenueCommandId() {
        explicit();
        f.logons();
        f.eodCut(DATE - 1, 10L);
        assertThat(f.of(RfqEvent.EOD_CUT)).as("no selection under way: written at once").singleElement()
                .satisfies(e -> assertThat(e.tradeId()).isEqualTo(10L));
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.hit(1L, 1L);
        f.eodCut(DATE, 11L);
        f.eodCut(DATE + 1, 12L);
        assertThat(f.of(RfqEvent.EOD_CUT)).hasSize(1);

        f.pass(f.lastCheckId());

        assertThat(f.of(RfqEvent.EOD_CUT)).extracting(RfqEvent::price, RfqEvent::tradeId)
                .containsExactly(tuple(DATE - 1, 10L), tuple(DATE, 11L), tuple(DATE + 1, 12L));
    }

    @Test
    @DisplayName("a start under end with the cut held ends the selections and writes the marker")
    void aStartUnderEndWithTheCutHeldEndsTheSelectionsAndWritesTheMarker() {
        explicit();
        f.logons();
        f.request();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.quote(DEALER_B, 2L, OFFER_B);
        f.hit(1L, 1L);
        f.eodCut(DATE);
        f.hit(2L, 2L);

        RfqEngine restarted = f.engine(f.clock);
        restarted.start(f.log, f.journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_END));
        f.engine = restarted;

        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement()
                .satisfies(e -> assertThat(e.status()).isEqualTo(RfqEvent.RISK_ENDED));
        assertThat(f.of(RfqEvent.EOD_CUT)).hasSize(1);
        assertThat(f.of(RfqEvent.RISK_CHECK)).as("the deferred one never asked").hasSize(1);
        assertThat(restarted.cutHeld()).isFalse();
    }

    @Test
    @DisplayName("a start under rebuild keeps the cut held and its deferred selection")
    void aStartUnderRebuildKeepsTheCutHeldAndItsDeferredSelection() {
        explicit();
        f.logons();
        f.request();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.quote(DEALER_B, 2L, OFFER_B);
        f.hit(1L, 1L);
        long first = f.lastCheckId();
        f.eodCut(DATE);
        f.hit(2L, 2L);

        RfqEngine restarted = f.engine(f.clock);
        restarted.start(f.log, f.journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_REBUILD));
        f.engine = restarted;
        assertThat(restarted.cutHeld()).isTrue();

        f.pass(first);
        assertThat(f.of(RfqEvent.EOD_CUT)).hasSize(1);
        assertThat(f.lastCheck().rfqId()).isEqualTo(2L);
        assertThat(f.engine.pendingCheckCount()).isOne();
    }

    @Test
    @DisplayName("an rfq open across a rebuild into an explicit run keeps auto best")
    void anRfqOpenAcrossARebuildIntoAnExplicitRunKeepsAutoBest() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.quote(DEALER_B, 1L, OFFER_B);

        RfqEngine restarted = f.engine(f.clock);
        restarted.start(f.log, f.journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_REBUILD)); // the new run is EXPLICIT
        f.engine = restarted;
        f.fireTimers(START + WINDOW_MS);

        assertThat(f.of(RfqEvent.RISK_CHECK)).as("executed against its best quote, as it opened")
                .singleElement().satisfies(e -> assertThat(e.quoteId()).isEqualTo(1L));
        f.pass(f.lastCheckId());
        assertThat(fills()).hasSize(2);
    }
}
