/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRunSettings;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;

import static com.soliscode.market.rfq.RiskFixture.FIRM_AC;
import static com.soliscode.market.rfq.RiskFixture.FIRM_B;
import static com.soliscode.market.rfq.RiskFixture.FIRM_REQUESTER;
import static com.soliscode.market.rfq.RiskFixture.INSTRUMENT;
import static com.soliscode.market.rfq.RiskFixture.QTY;
import static com.soliscode.market.rfq.RiskFixture.START;
import static com.soliscode.market.rfq.RiskFixture.WINDOW_MS;
import static org.assertj.core.api.Assertions.assertThat;

/// ADR 066 (T-0614, section 5): a gateway's sessions cleared at its new epoch (`SESSIONS_CLEARED`, END and
/// REBUILD), and risk answered for each leg, the requester's leg deciding first. Sessions are numbered
/// `(producer << 16) | local`: the requester on gateway 1, dealer A on gateway 2, dealer B on gateway 3. Every
/// scenario replays to the same events and state, and its snapshot restores to the same state and events.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineClusterTest {

    private static final int REQUESTER = (1 << 16) | 1;
    private static final int DEALER_A = (2 << 16) | 1;
    private static final int DEALER_B = (3 << 16) | 1;
    /// Participant numbers, in logon order.
    private static final int P_A = 1;
    private static final long OFFER_A = 100_000L;
    private static final long OFFER_B = 101_000L;
    private static final String LIMIT = "Position limit exceeded";
    private static final String BLOCKED = "Dealer blocked";

    private final RiskFixture f = new RiskFixture(RfqRunSettings.EXECUTION_EXPLICIT);

    private void logons() {
        f.send(RiskFixture.logon(DEALER_A, "DLR-A", true, FIRM_AC));
        f.send(RiskFixture.logon(DEALER_B, "DLR-B", true, FIRM_B));
        f.send(RiskFixture.logon(REQUESTER, "BUY-SIDE", false, FIRM_REQUESTER));
    }

    /// A live (LIVE presentation) one-way buy request: RFQ 1.
    private void request() {
        TestRfqCommand c = TestRfqCommand.quoteRequest(0L, REQUESTER, INSTRUMENT, 0, QTY);
        c.terms = RiskFixture.terms(false);
        c.firmId = FIRM_REQUESTER;
        f.send(c);
    }

    private void quote(final int dealer, final long offer) {
        f.send(TestRfqCommand.quote(1L, dealer, 0L, offer - 1_000L, offer, QTY, 1));
    }

    /// RFQ 1, A's quote 1 (the best), and the requester's hit on it: its check pending.
    private long hitPending() {
        logons();
        request();
        quote(DEALER_A, OFFER_A);
        quote(DEALER_B, OFFER_B);
        f.send(TestRfqCommand.hitLift(1L, REQUESTER, 1L));
        return f.lastCheckId();
    }

    private void cleared(final int producer, final int mode) {
        f.send(SessionsCleared.of(producer, mode));
    }

    private void answer(final long checkId, final int legs, final int verdict, final String text) {
        f.send(TestRfqCommand.riskAnswer(checkId, legs, verdict, text,
            verdict == RfqCommand.RISK_DEALER_BLOCKED ? RfqCommand.BLOCKED_SCOPE_PARTICIPANT
                : RfqCommand.BLOCKED_SCOPE_NONE, verdict == RfqCommand.RISK_DEALER_BLOCKED ? P_A : 0));
    }

    private List<RfqEvent> to(final int session, final int type, final int from) {
        return f.after(from).stream().filter(e -> e.targetSessionId() == session && e.eventType() == type).toList();
    }

    private boolean aQuoteLive() {
        RfqProcessor p = f.engine.processorOf(1L);
        return p != null && p.quoteCollector().liveQuoteOf(P_A) != null;
    }

    // --- SESSIONS_CLEARED ------------------------------------------------------------------------------

    @Test
    @DisplayName("the command is type 15 and carries its producer and mode")
    void theCommandIsType15AndCarriesItsProducerAndMode() {
        RfqCommand c = SessionsCleared.of(2, SessionsCleared.REBUILD);

        assertThat(c.commandType()).isEqualTo(15);
        assertThat(c.sessionId()).isEqualTo(2);
        assertThat(c.side()).isEqualTo(SessionsCleared.REBUILD);
    }

    @Test
    @DisplayName("REBUILD clears the producer's sessions without the disconnect rules and the RFQ goes on")
    void rebuildClearsTheProducersSessionsWithoutTheDisconnectRules() {
        logons();
        request();
        quote(DEALER_A, OFFER_A);
        int before = f.size();

        cleared(2, SessionsCleared.REBUILD);

        assertThat(f.engine.liveSessions()).doesNotContainKey(DEALER_A).containsKeys(REQUESTER, DEALER_B);
        assertThat(f.engine.onlineDealers()).doesNotContain(P_A);
        assertThat(f.after(before)).as("nothing told, nothing withdrawn").isEmpty();
        assertThat(aQuoteLive()).isTrue();
        cleared(1, SessionsCleared.REBUILD);
        assertThat(f.engine.processorOf(1L)).as("the RFQ goes on").isNotNull();
    }

    @Test
    @DisplayName("END ends the requester's RFQs telling the requester and every dealer it invited")
    void endEndsTheRequestersRfqsTellingEveryDealerItInvited() {
        logons();
        request();
        quote(DEALER_A, OFFER_A); // B invited, not quoted
        int before = f.size();

        cleared(1, SessionsCleared.END);

        assertThat(to(REQUESTER, RfqEvent.RFQ_ENDED, before)).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(RfqEngine.REQUESTER_DISCONNECTED));
        assertThat(to(DEALER_B, RfqEvent.RFQ_ENDED, before)).as("a dealer invited, not quoted").singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(RfqEngine.REQUESTER_DISCONNECTED));
        assertThat(to(DEALER_A, RfqEvent.DEALER_NOTICE, before)).as("the dealer quoting").hasSize(1);
        assertThat(f.engine.processorOf(1L)).isNull();
        assertThat(f.engine.liveSessions()).doesNotContainKey(REQUESTER);
    }

    @Test
    @DisplayName("END withdraws a dealer's live quote on another gateway's RFQ and its withdrawals are done")
    void endWithdrawsADealersLiveQuote() {
        logons();
        request();
        quote(DEALER_A, OFFER_A);
        int before = f.size();

        cleared(2, SessionsCleared.END);

        assertThat(aQuoteLive()).isFalse();
        assertThat(to(REQUESTER, RfqEvent.QUOTE_STATUS, before)).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(RfqEngine.DEALER_DISCONNECTED));
        assertThat(f.after(before)).filteredOn(e -> e.eventType() == RfqEvent.WITHDRAWALS_DONE).hasSize(1);
        assertThat(f.engine.processorOf(1L)).as("the requester is elsewhere").isNotNull();
    }

    @Test
    @DisplayName("END with the requester's check pending resolves it ended and a late pass is passed over")
    void endWithTheRequestersCheckPendingResolvesItEnded() {
        long checkId = hitPending();

        cleared(1, SessionsCleared.END);
        f.pass(checkId);

        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement()
            .satisfies(e -> assertThat(e.status()).isEqualTo(RfqEvent.RISK_ENDED));
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).isEmpty();
        assertThat(f.engine.processorOf(1L)).isNull();
        assertThat(f.engine.pendingCheckCount()).isZero();
    }

    @Test
    @DisplayName("END with the held dealer on the producer refuses the check as the dealer's and a waiting "
        + "selection timeout then fires")
    void endWithTheHeldDealerOnTheProducerRefusesTheCheckAsTheDealers() {
        logons();
        request();
        quote(DEALER_A, OFFER_A);
        quote(DEALER_B, OFFER_B);
        f.fireTimers(START + WINDOW_MS); // quoting closes: the selection deadline is armed
        long deadline = f.engine.processorOf(1L).held().selectionDeadlineMs();
        f.now.set(deadline - 1_000L); // the risk timeout comes after the selection deadline
        f.send(TestRfqCommand.hitLift(1L, REQUESTER, 1L));
        f.fireTimers(deadline); // waits for the answer
        assertThat(f.engine.pendingCheckCount()).isOne();
        int before = f.size();

        cleared(2, SessionsCleared.END);

        assertThat(to(REQUESTER, RfqEvent.RESPONSE_REJECTED, before)).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(RfqEngine.DEALER_DISCONNECTED));
        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement()
            .satisfies(e -> assertThat(e.status()).isEqualTo(RfqEvent.RISK_REFUSED));
        assertThat(to(REQUESTER, RfqEvent.RFQ_ENDED, before)).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo("Selection timeout expired"));
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).isEmpty();
    }

    // --- per-leg risk answers ------------------------------------------------------------------------------

    @Test
    @DisplayName("each leg's pass in its own answer trades once both are in")
    void eachLegsPassInItsOwnAnswerTradesOnceBothAreIn() {
        long checkId = hitPending();

        answer(checkId, RfqCommand.RISK_LEG_DEALER, RfqCommand.RISK_PASS, "");
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).isEmpty();
        answer(checkId, RfqCommand.RISK_LEG_DEALER, RfqCommand.RISK_DEALER_BLOCKED, BLOCKED);
        assertThat(f.engine.pendingCheckCount()).as("a second answer for a leg is passed over").isOne();
        answer(checkId, RfqCommand.RISK_LEG_REQUESTER, RfqCommand.RISK_PASS, "");

        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2);
        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement()
            .satisfies(e -> assertThat(e.status()).isEqualTo(RfqEvent.RISK_TRADED));
    }

    @Test
    @DisplayName("both legs refusing, the dealer's first: the requester's refusal is the trade's and the quote stays")
    void bothLegsRefusingTheDealersFirst() {
        long checkId = hitPending();

        answer(checkId, RfqCommand.RISK_LEG_DEALER, RfqCommand.RISK_DEALER_BLOCKED, BLOCKED);
        assertThat(f.engine.pendingCheckCount()).as("the requester's leg decides first").isOne();
        answer(checkId, RfqCommand.RISK_LEG_REQUESTER, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(LIMIT));
        assertThat(aQuoteLive()).as("the dealer's quote stays").isTrue();
    }

    @Test
    @DisplayName("both legs refusing, the requester's first: the requester's refusal is the trade's and the quote "
        + "stays")
    void bothLegsRefusingTheRequestersFirst() {
        long checkId = hitPending();

        answer(checkId, RfqCommand.RISK_LEG_REQUESTER, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);
        answer(checkId, RfqCommand.RISK_LEG_DEALER, RfqCommand.RISK_DEALER_BLOCKED, BLOCKED);

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(LIMIT));
        assertThat(aQuoteLive()).as("the dealer's quote stays").isTrue();
        assertThat(f.of(RfqEvent.RISK_RESOLVED)).hasSize(1);
    }

    @Test
    @DisplayName("the dealer's refusal kept until the requester's leg passes is then acted on")
    void theDealersRefusalIsActedOnOnceTheRequestersLegPasses() {
        long checkId = hitPending();

        answer(checkId, RfqCommand.RISK_LEG_DEALER, RfqCommand.RISK_DEALER_BLOCKED, BLOCKED);
        answer(checkId, RfqCommand.RISK_LEG_REQUESTER, RfqCommand.RISK_PASS, "");

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
            .satisfies(e -> assertThat(e.text()).isEqualTo(BLOCKED));
        assertThat(aQuoteLive()).as("withdrawn by the venue").isFalse();
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).isEmpty();
    }
}
