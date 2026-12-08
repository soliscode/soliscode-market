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
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;

import static com.soliscode.market.rfq.RiskFixture.DEALER_A;
import static com.soliscode.market.rfq.RiskFixture.DEALER_B;
import static com.soliscode.market.rfq.RiskFixture.DEALER_C;
import static com.soliscode.market.rfq.RiskFixture.FIRM_AC;
import static com.soliscode.market.rfq.RiskFixture.FIRM_REQUESTER;
import static com.soliscode.market.rfq.RiskFixture.INSTRUMENT;
import static com.soliscode.market.rfq.RiskFixture.P_A;
import static com.soliscode.market.rfq.RiskFixture.P_REQUESTER;
import static com.soliscode.market.rfq.RiskFixture.QTY;
import static com.soliscode.market.rfq.RiskFixture.REQUESTER;
import static com.soliscode.market.rfq.RiskFixture.REQUESTER_ACCOUNT;
import static com.soliscode.market.rfq.RiskFixture.START;
import static com.soliscode.market.rfq.RiskFixture.WINDOW_MS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

/// ADR 065 (T-0310, section 6): at a hit or a counter's acceptance the engine holds the trade and asks the
/// requester's gateway (`RISK_CHECK`); the answer, in log order, executes it or takes today's refusal path; a
/// blocked dealer's quotes inside the blocked scope are withdrawn on every RFQ; everything after the acceptance
/// that acts on the RFQ waits for the answer and is then applied, each at its own logged time; the timeout
/// refuses; every end of a check is journaled (`RISK_RESOLVED`); a start ends (END) or keeps (REBUILD) a
/// pending check. Every scenario replays to the same events and state.
@Tag("unit")
@ExtendWith(RfqReplayExtension.class)
class RfqEngineRiskTest {

    private static final long OFFER_A = 100_000L;
    private static final long OFFER_B = 101_000L;
    private static final String LIMIT = "Position limit exceeded";

    private final RiskFixture f = new RiskFixture(RfqRunSettings.EXECUTION_EXPLICIT);

    @AfterEach
    void replaysToTheSameEventsAndState() {
        f.assertReplayEqual();
    }

    /// RFQ 1, quotes 1 (A, the best) and 2 (B), and the requester's hit on quote 1: its check pending.
    private long hitPending() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A, 0L, 7);
        f.quote(DEALER_B, 1L, OFFER_B);
        f.hit(1L, 1L);
        return f.lastCheckId();
    }

    private List<RfqEvent> to(final int session, final int type) {
        return f.of(type).stream().filter(e -> e.targetSessionId() == session).toList();
    }

    // --- the check ----------------------------------------------------------------------------------------

    @Test
    @DisplayName("a hit holds the trade and journals its check with both legs and nothing trades")
    void aHitHoldsTheTradeAndJournalsItsCheckWithBothLegsAndNothingTrades() {
        long checkId = hitPending();

        assertThat(checkId).isEqualTo((f.log.lastSeqNo() << 16) | 1L);
        RfqEvent check = f.lastCheck();
        assertThat(check.targetSessionId()).as("never sent").isZero();
        assertThat(check.rfqId()).isEqualTo(1L);
        assertThat(check.quoteId()).isEqualTo(1L);
        assertThat(check.instrumentId()).isEqualTo(INSTRUMENT);
        assertThat(List.of(check.participantId(), check.firmId(), check.accountId(), check.side()))
                .containsExactly(P_REQUESTER, FIRM_REQUESTER, REQUESTER_ACCOUNT, 0);
        assertThat(List.of(check.price(), check.quantity())).containsExactly(OFFER_A, QTY);
        assertThat(List.of(check.counterpartyId(), check.counterpartyFirmId(), check.counterpartyAccountId(),
                check.counterpartySide())).containsExactly(P_A, FIRM_AC, 7, 1);
        assertThat(List.of(check.counterpartyPrice(), check.counterpartyQuantity())).containsExactly(OFFER_A, QTY);
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).isEmpty();
        assertThat(f.engine.pendingCheckCount()).isOne();
        assertThat(f.timers.sent()).isEmpty();
    }

    @Test
    @DisplayName("a pass executes the held trade its legs carrying the check and resolved traded after them")
    void aPassExecutesTheHeldTradeItsLegsCarryingTheCheckAndResolvedTradedAfterThem() {
        long checkId = hitPending();
        int before = f.size();

        f.pass(checkId);

        List<RfqEvent> fills = f.of(RfqEvent.TRADE_EXECUTED);
        assertThat(fills).extracting(RfqEvent::targetSessionId, RfqEvent::checkId, RfqEvent::price)
                .containsExactly(tuple(REQUESTER, checkId, OFFER_A), tuple(DEALER_A, checkId, OFFER_A));
        List<Integer> types = f.typesAfter(before);
        assertThat(types.lastIndexOf(RfqEvent.RISK_RESOLVED)).isGreaterThan(types.lastIndexOf(RfqEvent.TRADE_EXECUTED));
        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement().satisfies(e -> {
            assertThat(e.checkId()).isEqualTo(checkId);
            assertThat(e.rfqId()).isEqualTo(1L);
            assertThat(e.status()).isEqualTo(RfqEvent.RISK_TRADED);
        });
        assertThat(f.engine.pendingCheckCount()).isZero();
    }

    @Test
    @DisplayName("a requesters refusal refuses the hit with its text and another quote may then be hit")
    void aRequestersRefusalRefusesTheHitWithItsTextAndAnotherQuoteMayThenBeHit() {
        long checkId = hitPending();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(LIMIT));
        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement()
                .satisfies(e -> assertThat(e.status()).isEqualTo(RfqEvent.RISK_REFUSED));
        f.hit(1L, 2L);
        f.pass(f.lastCheckId());
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_B));
    }

    @Test
    @DisplayName("a requester blocked with no text is refused with the venues text")
    void aRequesterBlockedWithNoTextIsRefusedWithTheVenuesText() {
        long checkId = hitPending();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_BLOCKED, "");

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqEngine.RISK_REFUSED));
        assertThat(f.engine.processorOf(1L)).isNotNull();
    }

    @Test
    @DisplayName("the dealers limit keeps the quote live")
    void theDealersLimitKeepsTheQuoteLive() {
        long checkId = hitPending();
        f.refuse(checkId, RfqCommand.RISK_DEALER_LIMIT, "");
        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqRiskCheck.DEALER_LIMIT_TEXT));
        assertThat(withdrawnByVenue(DEALER_A)).isEmpty();
    }

    @Test
    @DisplayName("the dealers limit withdraws the quote when the run says so")
    void theDealersLimitWithdrawsTheQuoteWhenTheRunSaysSo() {
        f.startWith(RiskFixture.settings(4, 8, RfqRunSettings.EXECUTION_EXPLICIT,
                RfqRunSettings.DEALER_LIMIT_WITHDRAW_QUOTE));
        long checkId = hitPending();
        f.refuse(checkId, RfqCommand.RISK_DEALER_LIMIT, RfqRiskCheck.DEALER_LIMIT_TEXT);
        assertThat(withdrawnByVenue(DEALER_A)).extracting(RfqEvent::quoteId).containsExactly(1L);
    }

    private List<RfqEvent> withdrawnByVenue(final int dealer) {
        return to(dealer, RfqEvent.QUOTE_STATUS).stream()
                .filter(e -> e.status() == 6 && RfqProcessor.WITHDRAWN_BY_VENUE.equals(e.text())).toList();
    }

    // --- the blocked scope (Rule RK-5) ---------------------------------------------------------------------

    /// RFQs 1 and 2 with quotes of A (accounts 7 and 8), B and C on each; the hit on RFQ 1's quote of A.
    private long blockedScopeScenario() {
        f.logons();
        f.request();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A, 0L, 7);  // quote 1
        f.quote(DEALER_B, 1L, OFFER_B);         // quote 2
        f.quote(DEALER_C, 1L, OFFER_B + 1);     // quote 3
        f.quote(DEALER_A, 2L, OFFER_A, 0L, 8);  // quote 4
        f.quote(DEALER_B, 2L, OFFER_B, 0L, 7);  // quote 5
        f.quote(DEALER_C, 2L, OFFER_B + 1);     // quote 6
        f.hit(1L, 1L);
        return f.lastCheckId();
    }

    private List<Long> withdrawnQuotes() {
        return f.of(RfqEvent.QUOTE_STATUS).stream()
                .filter(e -> e.targetSessionId() != REQUESTER && e.status() == 6
                        && RfqProcessor.WITHDRAWN_BY_VENUE.equals(e.text()))
                .map(RfqEvent::quoteId).toList();
    }

    @Test
    @DisplayName("a dealer blocked by its session withdraws its quotes on every rfq")
    void aDealerBlockedByItsSessionWithdrawsItsQuotesOnEveryRfq() {
        long checkId = blockedScopeScenario();

        f.answer(checkId, RfqCommand.RISK_DEALER_BLOCKED, "Kill switch active",
                RfqCommand.BLOCKED_SCOPE_PARTICIPANT, P_A);

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Kill switch active"));
        assertThat(withdrawnQuotes()).containsExactly(1L, 4L);
    }

    @Test
    @DisplayName("a dealer blocked by its firm withdraws every quote of the firms dealers")
    void aDealerBlockedByItsFirmWithdrawsEveryQuoteOfTheFirmsDealers() {
        long checkId = blockedScopeScenario();

        f.answer(checkId, RfqCommand.RISK_DEALER_BLOCKED, "", RfqCommand.BLOCKED_SCOPE_FIRM, FIRM_AC);

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqRiskCheck.DEALER_BLOCKED_TEXT));
        assertThat(withdrawnQuotes()).containsExactly(1L, 3L, 4L, 6L);
    }

    @Test
    @DisplayName("a dealer blocked by an account withdraws every quote naming the account")
    void aDealerBlockedByAnAccountWithdrawsEveryQuoteNamingTheAccount() {
        long checkId = blockedScopeScenario();

        f.answer(checkId, RfqCommand.RISK_DEALER_BLOCKED, "", RfqCommand.BLOCKED_SCOPE_ACCOUNT, 7);

        assertThat(withdrawnQuotes()).containsExactly(1L, 5L);
    }

    @Test
    @DisplayName("a dealer blocked naming no scope withdraws the held dealers quotes")
    void aDealerBlockedNamingNoScopeWithdrawsTheHeldDealersQuotes() {
        long checkId = blockedScopeScenario();

        f.answer(checkId, RfqCommand.RISK_DEALER_BLOCKED, "", RfqCommand.BLOCKED_SCOPE_NONE, 0);

        assertThat(withdrawnQuotes()).containsExactly(1L, 4L);
    }

    @Test
    @DisplayName("a quote another check holds inside the blocked scope is withdrawn after that checks answer")
    void aQuoteAnotherCheckHoldsInsideTheBlockedScopeIsWithdrawnAfterThatChecksAnswer() {
        long first = blockedScopeScenario();
        f.hit(2L, 4L);
        long second = f.lastCheckId();

        f.answer(first, RfqCommand.RISK_DEALER_BLOCKED, "", RfqCommand.BLOCKED_SCOPE_PARTICIPANT, P_A);
        assertThat(withdrawnQuotes()).containsExactly(1L);

        f.refuse(second, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);
        assertThat(withdrawnQuotes()).containsExactly(1L, 4L);
    }

    // --- what waits for the answer ------------------------------------------------------------------------

    @Test
    @DisplayName("the held quotes cancel waits and after a pass the trade stands and the cancel is answered")
    void theHeldQuotesCancelWaitsAndAfterAPassTheTradeStandsAndTheCancelIsAnswered() {
        long checkId = hitPending();
        int before = f.size();
        f.cancel(DEALER_A, 1L, 1L);
        assertThat(f.size()).as("the cancel waits").isEqualTo(before);

        f.pass(checkId);

        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2);
        List<RfqEvent> after = f.after(before);
        int resolved = f.typesAfter(before).indexOf(RfqEvent.RISK_RESOLVED);
        RfqEvent answered = to(DEALER_A, RfqEvent.QUOTE_STATUS).getLast();
        assertThat(answered.status()).as("Quote Not Found").isEqualTo(9);
        assertThat(after.indexOf(answered)).isGreaterThan(resolved);
    }

    @Test
    @DisplayName("the held quotes cancel after a refusal withdraws it")
    void theHeldQuotesCancelAfterARefusalWithdrawsIt() {
        long checkId = hitPending();
        f.cancel(DEALER_A, 1L, 0L); // its live quote on the RFQ

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(DEALER_A, RfqEvent.QUOTE_STATUS).getLast())
                .satisfies(e -> assertThat(e.status()).as("Canceled All").isEqualTo(4));
    }

    @Test
    @DisplayName("two updates of the held quote wait and are applied in order after a refusal")
    void twoUpdatesOfTheHeldQuoteWaitAndAreAppliedInOrderAfterARefusal() {
        long checkId = hitPending();
        int before = f.size();
        f.quote(DEALER_A, 1L, OFFER_A - 10);
        f.quote(DEALER_A, 1L, OFFER_A - 20);
        assertThat(f.typesAfter(before)).as("both wait").isEmpty();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(REQUESTER, RfqEvent.QUOTE_PRESENTED)).extracting(RfqEvent::quoteId, RfqEvent::offerPrice)
                .endsWith(tuple(3L, OFFER_A - 10), tuple(4L, OFFER_A - 20));
        assertThat(to(DEALER_A, RfqEvent.QUOTE_STATUS)).extracting(RfqEvent::quoteId, RfqEvent::status)
                .endsWith(tuple(3L, 0), tuple(4L, 0));
    }

    @Test
    @DisplayName("an update of the held quote after a pass is refused the rfq having traded")
    void anUpdateOfTheHeldQuoteAfterAPassIsRefusedTheRfqHavingTraded() {
        long checkId = hitPending();
        f.quote(DEALER_A, 1L, OFFER_A - 10);

        f.pass(checkId);

        assertThat(to(DEALER_A, RfqEvent.QUOTE_STATUS).getLast()).satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(3L);
            assertThat(e.status()).isEqualTo(5);
        });
    }

    @Test
    @DisplayName("a cancel then an update of the held quote are each answered in order")
    void aCancelThenAnUpdateOfTheHeldQuoteAreEachAnsweredInOrder() {
        long checkId = hitPending();
        f.cancel(DEALER_A, 1L, 1L);
        f.quote(DEALER_A, 1L, OFFER_A - 10);

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(DEALER_A, RfqEvent.QUOTE_STATUS)).extracting(RfqEvent::quoteId, RfqEvent::status)
                .endsWith(tuple(1L, 1), tuple(3L, 0));
    }

    @Test
    @DisplayName("another dealers quote cancel and update go on as usual while the check is pending")
    void anotherDealersQuoteCancelAndUpdateGoOnAsUsualWhileTheCheckIsPending() {
        long checkId = hitPending();
        f.quote(DEALER_B, 1L, OFFER_B - 10);
        assertThat(to(DEALER_B, RfqEvent.QUOTE_STATUS).getLast().quoteId()).isEqualTo(3L);
        f.cancel(DEALER_B, 1L, 3L);
        assertThat(to(DEALER_B, RfqEvent.QUOTE_STATUS).getLast().status()).isEqualTo(1);

        f.pass(checkId);
        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2);
    }

    @Test
    @DisplayName("a new acceptance a counter and a counter answer on the pending rfq are refused selection in progress")
    void aNewAcceptanceACounterAndACounterAnswerOnThePendingRfqAreRefusedSelectionInProgress() {
        long checkId = hitPending();

        f.hit(1L, 2L);
        f.counter(1L, 2L, OFFER_B - 500);
        f.dealerAccepts(DEALER_B, 1L, 2L);

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.SELECTION_IN_PROGRESS));
        assertThat(to(REQUESTER, RfqEvent.QUOTE_STATUS)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.SELECTION_IN_PROGRESS));
        assertThat(to(DEALER_B, RfqEvent.QUOTE_STATUS)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.SELECTION_IN_PROGRESS));
        assertThat(f.engine.pendingCheckCount()).isOne();
        f.pass(checkId);
    }

    @Test
    @DisplayName("the held dealers pass waits")
    void theHeldDealersPassWaits() {
        long checkId = hitPending();
        TestRfqCommand pass = new TestRfqCommand();
        pass.commandType = 6;
        pass.sessionId = DEALER_A;
        pass.rfqId = 1L;
        f.send(pass);
        assertThat(to(REQUESTER, RfqEvent.QUOTE_STATUS)).isEmpty();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(REQUESTER, RfqEvent.QUOTE_STATUS)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("The dealer passed"));
    }

    @Test
    @DisplayName("the held dealers disconnect waits and then withdraws its quote")
    void theHeldDealersDisconnectWaitsAndThenWithdrawsItsQuote() {
        long checkId = hitPending();
        f.send(RiskFixture.logoff(DEALER_A, true));
        assertThat(f.of(RfqEvent.ENDED_RECORD)).isEmpty();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(f.of(RfqEvent.ENDED_RECORD)).singleElement().satisfies(e -> {
            assertThat(e.quoteId()).isEqualTo(1L);
            assertThat(e.text()).isEqualTo(RfqEngine.DEALER_DISCONNECTED);
        });
    }

    @Test
    @DisplayName("the held dealers withdrawals are reported done only after its held quote is withdrawn")
    void theHeldDealersWithdrawalsAreReportedDoneOnlyAfterItsHeldQuoteIsWithdrawn() {
        long checkId = hitPending();
        f.send(RiskFixture.logoff(DEALER_A, true));
        assertThat(f.of(RfqEvent.WITHDRAWALS_DONE)).as("the logon gate stays shut").isEmpty();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        List<Integer> types = f.events().stream().map(RfqEvent::eventType).toList();
        assertThat(f.of(RfqEvent.WITHDRAWALS_DONE)).singleElement()
                .satisfies(e -> assertThat(e.participantId()).isEqualTo(P_A));
        assertThat(types.indexOf(RfqEvent.WITHDRAWALS_DONE)).isGreaterThan(types.indexOf(RfqEvent.ENDED_RECORD));
    }

    @Test
    @DisplayName("the held dealers withdrawals are reported done after a pass that traded its quote")
    void theHeldDealersWithdrawalsAreReportedDoneAfterAPassThatTradedItsQuote() {
        long checkId = hitPending();
        f.send(RiskFixture.logoff(DEALER_A, true));
        f.send(RiskFixture.logon(DEALER_A, "DLR-A", true, FIRM_AC));
        f.send(RiskFixture.logoff(DEALER_A, true));
        assertThat(f.of(RfqEvent.WITHDRAWALS_DONE)).as("the first withdrawal still waits").isEmpty();

        f.pass(checkId);

        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2);
        assertThat(f.of(RfqEvent.WITHDRAWALS_DONE)).singleElement()
                .satisfies(e -> assertThat(e.participantId()).isEqualTo(P_A));
    }

    @Test
    @DisplayName("a start under end reports the held dealers withdrawals done")
    void aStartUnderEndReportsTheHeldDealersWithdrawalsDone() {
        hitPending();
        f.send(RiskFixture.logoff(DEALER_A, true));

        RfqEngine restarted = f.engine(f.clock);
        restarted.start(f.log, f.journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_END));
        f.engine = restarted;

        assertThat(f.of(RfqEvent.WITHDRAWALS_DONE)).singleElement()
                .satisfies(e -> assertThat(e.participantId()).isEqualTo(P_A));
    }

    @Test
    @DisplayName("the requesters disconnect waits a pass trades and a refusal then ends the rfq")
    void theRequestersDisconnectWaitsAPassTradesAndARefusalThenEndsTheRfq() {
        long checkId = hitPending();
        f.send(RiskFixture.logoff(REQUESTER, false));
        assertThat(f.of(RfqEvent.RFQ_ENDED)).isEmpty();
        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);
        assertThat(f.of(RfqEvent.RFQ_ENDED)).first()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqEngine.REQUESTER_DISCONNECTED));
        assertThat(f.engine.processorOf(1L)).isNull();
    }

    @Test
    @DisplayName("the requesters disconnect after a pass leaves the trade standing")
    void theRequestersDisconnectAfterAPassLeavesTheTradeStanding() {
        long checkId = hitPending();
        f.send(RiskFixture.logoff(REQUESTER, false));

        f.pass(checkId);

        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2);
        assertThat(f.of(RfqEvent.ENDED_RECORD)).isEmpty();
    }

    @Test
    @DisplayName("the requesters pass waits")
    void theRequestersPassWaits() {
        long checkId = hitPending();
        f.send(TestRfqCommand.requesterPass(1L, REQUESTER));
        assertThat(f.of(RfqEvent.RFQ_ENDED)).isEmpty();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(REQUESTER, RfqEvent.RFQ_ENDED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("The requester passed"));
    }

    @Test
    @DisplayName("the instrument closed waits and a refusal then ends the rfq while other rfqs end at once")
    void theInstrumentClosedWaitsAndARefusalThenEndsTheRfqWhileOtherRfqsEndAtOnce() {
        long checkId = hitPending();
        f.request(); // RFQ 2, no check
        f.instrumentClosed(false);
        assertThat(to(REQUESTER, RfqEvent.RFQ_ENDED)).extracting(RfqEvent::rfqId).containsExactly(2L);

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(REQUESTER, RfqEvent.RFQ_ENDED)).extracting(RfqEvent::rfqId, RfqEvent::text)
                .containsExactly(tuple(2L, "Instrument closed"), tuple(1L, "Instrument closed"));
    }

    @Test
    @DisplayName("the window timer waits and after a refusal quoting closes at its own logged time")
    void theWindowTimerWaitsAndAfterARefusalQuotingClosesAtItsOwnLoggedTime() {
        long close = START + WINDOW_MS;
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.now.set(close - 1_000L);
        f.hit(1L, 1L);
        long checkId = f.lastCheckId();
        f.fireTimers(close);
        RfqProcessor open = f.engine.processorOf(1L);
        assertThat(open).isNotNull();
        assertThat(open.quotingOpen()).as("the close waits").isTrue();

        f.now.set(close + 5_000L);
        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(open.quotingOpen()).isFalse();
        assertThat(open.held().selectionDeadlineMs()).as("30 s from the window's command")
                .isEqualTo(close + 30_000L);
    }

    @Test
    @DisplayName("the selection timer waits and a deadline already past fires after a refusal")
    void theSelectionTimerWaitsAndADeadlineAlreadyPastFiresAfterARefusal() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.fireTimers(START + WINDOW_MS); // quoting closes: the selection deadline 30 s on
        f.now.set(START + WINDOW_MS + 29_000L);
        f.hit(1L, 1L);
        long checkId = f.lastCheckId();
        f.fireTimers(START + WINDOW_MS + 30_000L);
        assertThat(f.of(RfqEvent.RFQ_ENDED)).isEmpty();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(REQUESTER, RfqEvent.RFQ_ENDED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Selection timeout expired"));
    }

    @Test
    @DisplayName("the held quotes expiry waits its acceptance judged at the hits time and a pass trades it")
    void theHeldQuotesExpiryWaitsItsAcceptanceJudgedAtTheHitsTimeAndAPassTradesIt() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A, START + 10_000L, 0);
        f.quote(DEALER_B, 1L, OFFER_B, START + 10_000L, 0);
        f.now.set(START + 9_000L);
        f.hit(1L, 1L);
        long checkId = f.lastCheckId();
        f.fireTimers(START + 10_000L);
        assertThat(f.of(RfqEvent.QUOTE_EXPIRED)).as("the other quote expires as usual")
                .extracting(RfqEvent::quoteId).containsOnly(2L);

        f.pass(checkId);

        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).allSatisfy(e -> assertThat(e.quoteId()).isEqualTo(1L));
    }

    @Test
    @DisplayName("the held quotes expiry applied after a refusal expires it")
    void theHeldQuotesExpiryAppliedAfterARefusalExpiresIt() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A, START + 10_000L, 0);
        f.quote(DEALER_B, 1L, OFFER_B);
        f.now.set(START + 9_000L);
        f.hit(1L, 1L);
        long checkId = f.lastCheckId();
        f.fireTimers(START + 10_000L);
        assertThat(f.of(RfqEvent.QUOTE_EXPIRED)).isEmpty();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(f.of(RfqEvent.QUOTE_EXPIRED)).extracting(RfqEvent::quoteId).contains(1L);
    }

    @Test
    @DisplayName("a counters acceptance is held its refusal ends the counter and its reply window then is stale")
    void aCountersAcceptanceIsHeldItsRefusalEndsTheCounterAndItsReplyWindowThenIsStale() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.quote(DEALER_B, 1L, OFFER_B);
        f.fireTimers(START + WINDOW_MS);
        f.counter(1L, 1L, OFFER_A - 500);
        f.now.set(START + WINDOW_MS + 29_000L);
        f.dealerAccepts(DEALER_A, 1L, 1L);
        RfqEvent check = f.lastCheck();
        assertThat(check.price()).isEqualTo(OFFER_A - 500);
        f.fireTimers(START + WINDOW_MS + 30_000L); // the reply window: waits

        f.refuse(check.checkId(), RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);

        assertThat(to(DEALER_A, RfqEvent.QUOTE_STATUS)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqProcessor.COUNTER_NOT_TRADED));
        assertThat(to(REQUESTER, RfqEvent.QUOTE_STATUS)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo("Counter ended: " + LIMIT));
        RfqProcessor open = f.engine.processorOf(1L);
        assertThat(open).isNotNull();
        assertThat(open.state()).isEqualTo(com.soliscode.market.api.RfqSessionState.QUOTES_PRESENTED);
    }

    @Test
    @DisplayName("a counters acceptance refused for the dealer tells the dealer the reason")
    void aCountersAcceptanceRefusedForTheDealerTellsTheDealerTheReason() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.counter(1L, 1L, OFFER_A - 500);
        f.dealerAccepts(DEALER_A, 1L, 1L);

        f.refuse(f.lastCheckId(), RfqCommand.RISK_DEALER_LIMIT, RfqRiskCheck.DEALER_LIMIT_TEXT);

        assertThat(to(DEALER_A, RfqEvent.QUOTE_STATUS)).last()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqRiskCheck.DEALER_LIMIT_TEXT));
    }

    @Test
    @DisplayName("a counters acceptance passed trades at the counters price with both references")
    void aCountersAcceptancePassedTradesAtTheCountersPrice() {
        f.logons();
        f.request();
        f.quote(DEALER_A, 1L, OFFER_A);
        f.counter(1L, 1L, OFFER_A - 500);
        f.dealerAccepts(DEALER_A, 1L, 1L);

        f.pass(f.lastCheckId());

        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2)
                .allSatisfy(e -> assertThat(e.price()).isEqualTo(OFFER_A - 500));
    }

    // --- late answers and the timeout ---------------------------------------------------------------------

    @Test
    @DisplayName("a second answer and an answer for no check are passed over")
    void aSecondAnswerAndAnAnswerForNoCheckArePassedOver() {
        long checkId = hitPending();
        f.pass(checkId);
        int after = f.size();

        f.refuse(checkId, RfqCommand.RISK_REQUESTER_LIMIT, LIMIT);
        f.pass(12345L);

        assertThat(f.size()).isEqualTo(after);
    }

    @Test
    @DisplayName("the timeout refuses risk check unavailable and a late answer is passed over")
    void theTimeoutRefusesRiskCheckUnavailableAndALateAnswerIsPassedOver() {
        long checkId = hitPending();

        f.fireTimers(START + RfqEngine.DEFAULT_RISK_ANSWER_TIMEOUT_MS);

        assertThat(f.of(RfqEvent.RESPONSE_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo(RfqEngine.RISK_CHECK_UNAVAILABLE));
        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement()
                .satisfies(e -> assertThat(e.status()).isEqualTo(RfqEvent.RISK_REFUSED));
        int after = f.size();
        f.pass(checkId);
        assertThat(f.size()).isEqualTo(after);
    }

    @Test
    @DisplayName("a risk timer of another deadline or another check is passed over")
    void aRiskTimerOfAnotherDeadlineOrAnotherCheckIsPassedOver() {
        long checkId = hitPending();
        TestRfqCommand stale = new TestRfqCommand();
        stale.commandType = 5;
        stale.timerType = RfqTimerCommandPublisher.RISK_TIMEOUT;
        stale.rfqId = 1L;
        stale.quoteId = checkId;
        stale.expireTimeMs = START + 1L;
        f.send(stale);
        TestRfqCommand other = TestRfqCommand.riskAnswer(0L, 0, "", 0, 0);
        other.commandType = 5;
        other.timerType = RfqTimerCommandPublisher.RISK_TIMEOUT;
        other.rfqId = 1L;
        other.quoteId = checkId + 1;
        other.expireTimeMs = START + RfqEngine.DEFAULT_RISK_ANSWER_TIMEOUT_MS;
        f.send(other);

        assertThat(f.engine.pendingCheckCount()).isOne();
        f.pass(checkId);
    }

    // --- starts -------------------------------------------------------------------------------------------

    @Test
    @DisplayName("a start under end ends a pending check resolved ended")
    void aStartUnderEndEndsAPendingCheckResolvedEnded() {
        long checkId = hitPending();
        RfqEngine restarted = f.engine(f.clock);
        restarted.start(f.log, f.journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_END));
        f.engine = restarted;

        assertThat(f.of(RfqEvent.RISK_RESOLVED)).singleElement().satisfies(e -> {
            assertThat(e.checkId()).isEqualTo(checkId);
            assertThat(e.status()).isEqualTo(RfqEvent.RISK_ENDED);
        });
        assertThat(restarted.pendingCheckCount()).isZero();
        assertThat(restarted.processorOf(1L)).isNull();
    }

    @Test
    @DisplayName("a start under rebuild keeps a pending check and its timer and its answer then trades")
    void aStartUnderRebuildKeepsAPendingCheckAndItsTimerAndItsAnswerThenTrades() {
        long checkId = hitPending();
        RfqEngine restarted = f.engine(f.clock);
        f.timerPublisher.fireExpired(Long.MAX_VALUE); // the last run's timers gone
        restarted.start(f.log, f.journal.readerAfter(0), RfqEventComparator.FIELDS,
                RfqEngineTestSupport.settings(RfqRunSettings.RESTART_REBUILD));
        f.engine = restarted;
        assertThat(restarted.pendingCheckCount()).isOne();
        assertThat(f.timerPublisher.pendingTimerCount()).as("the window's and the check's").isEqualTo(2);

        f.send(RiskFixture.logon(REQUESTER, "BUY-SIDE", false, FIRM_REQUESTER));
        f.send(RiskFixture.logon(DEALER_A, "DLR-A", true, FIRM_AC));
        f.pass(checkId);

        assertThat(f.of(RfqEvent.TRADE_EXECUTED)).hasSize(2);
    }

    // --- the run's capacities -----------------------------------------------------------------------------

    @Test
    @DisplayName("the runs most rfqs and most dealers act and the pool grows at the start")
    void theRunsMostRfqsAndMostDealersActAndThePoolGrowsAtTheStart() {
        f.startWith(RiskFixture.settings(1, 1, RfqRunSettings.EXECUTION_EXPLICIT,
                RfqRunSettings.DEALER_LIMIT_KEEP_QUOTE));
        f.logons();
        f.request();
        f.request();

        assertThat(f.of(RfqEvent.INVITATION)).hasSize(1);
        assertThat(f.of(RfqEvent.REQUEST_REJECTED)).singleElement()
                .satisfies(e -> assertThat(e.text()).isEqualTo("RFQ capacity exceeded"));

        RfqProcessorPool pool = new RfqProcessorPool(2, 2, new QuoteTypeEnforcer(false, 1));
        pool.ensureCapacity(4, 6);
        assertThat(pool.available()).isEqualTo(4);
        RfqProcessor claimed = pool.claim();
        assertThat(claimed).isNotNull();
        assertThat(claimed.dealerCapacity()).isEqualTo(6);
        pool.ensureCapacity(3, 0);
        assertThat(pool.claimed()).isOne();
    }
}
