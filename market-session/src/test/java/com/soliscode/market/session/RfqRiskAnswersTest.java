/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.Account;
import com.soliscode.market.api.Firm;
import com.soliscode.market.api.NotionalBasis;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.api.RfqRiskCheck;
import com.soliscode.market.refdata.InMemoryMembershipService;
import com.soliscode.market.refdata.InMemorySystemConfigService;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310, section 6): the requester's gateway answers the engine's risk checks ([RfqRiskAnswers]):
/// each verdict, the blocked scope, the trades in flight counted on a pass and released on the check's
/// `RISK_RESOLVED`, a full queue that keeps the answer without blocking, and the start-up's checks.
@Tag("unit")
class RfqRiskAnswersTest {

    private static final int INSTRUMENT = 100;
    private static final int REQ = 1;
    private static final int DEALER = 2;
    private static final int REQ_SESSION = 11;
    private static final int DEALER_SESSION = 12;
    private static final int REQ_FIRM = 1;
    private static final int DEALER_FIRM = 2;
    private static final int REQ_ACCOUNT = 7;
    private static final int DEALER_ACCOUNT = 8;
    private static final long PRICE = 1_000_000_000L;
    private static final long QTY = 100L;

    private final InMemorySystemConfigService config = new InMemorySystemConfigService();
    private final InMemoryMembershipService membership = new InMemoryMembershipService();
    private final KillSwitchRegistry killSwitch = new KillSwitchRegistry();
    private final RfqPreTradeRisk risk = new RfqPreTradeRisk(killSwitch, membership,
            new LimitResolver(config, membership), new PositionStore(), new DailyVolumeStore(),
            new RfqTradesInFlight());
    private final BoundedRfqTransport queue = new BoundedRfqTransport(100);
    private final RfqIds ids = new RfqIds(16);
    private final RfqRiskAnswers answers = new RfqRiskAnswers(risk, new RfqCommandOutbox(queue), ids,
            compId -> Map.of("REQ1", REQ_SESSION, "DLR1", DEALER_SESSION).getOrDefault(compId, -1));

    RfqRiskAnswersTest() {
        membership.applyFirmCreated(new Firm(REQ_FIRM, "alpha", false, false, 0L, 0L), Principal.SYSTEM);
        membership.applyFirmCreated(new Firm(DEALER_FIRM, "beta", false, false, 0L, 0L), Principal.SYSTEM);
        ids.onJournaled(TestRfqEvent.participant(REQ, "REQ1"));
        ids.onJournaled(TestRfqEvent.participant(DEALER, "DLR1"));
    }

    private static TestRfqEvent check(final long checkId) {
        return TestRfqEvent.of(RfqEvent.RISK_CHECK).check(checkId).rfq(1).quote(1).instrument(INSTRUMENT)
                .participant(REQ).firm(REQ_FIRM).account(REQ_ACCOUNT).side(0).price(PRICE).quantity(QTY)
                .dealerLeg(DEALER, DEALER_FIRM, DEALER_ACCOUNT, 1, PRICE, QTY);
    }

    private static TestRfqEvent resolved(final long checkId, final int outcome) {
        return TestRfqEvent.of(RfqEvent.RISK_RESOLVED).check(checkId).rfq(1).status(outcome);
    }

    private RfqCommand lastAnswer() {
        RfqCommand answer = queue.taken().get(queue.taken().size() - 1);
        assertThat(answer.commandType()).isEqualTo(14);
        return answer;
    }

    private void account(final int id, final int firm, final long maxNotional) {
        membership.applyAccountCreated(new Account(id, firm, "BOOK-" + id, false, maxNotional, 0L, 0L, 0L, 0L, 0L,
                0L, 0L, 0L), Principal.SYSTEM);
    }

    @Test
    @DisplayName("a trade within the limits passes and counts in flight until its check is resolved")
    void aPassCountsInFlightUntilResolved() {
        answers.read(check(65_537L), true);
        RfqCommand answer = lastAnswer();
        assertThat(answer.checkId()).isEqualTo(65_537L);
        assertThat(answer.riskVerdict()).isEqualTo(RfqCommand.RISK_PASS);
        assertThat(answer.riskText()).isEmpty();
        assertThat(answer.blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_NONE);
        assertThat(risk.inFlight()).isEqualTo(1);
        assertThat(answers.answered()).isEqualTo(1);

        answers.read(resolved(65_537L, RfqEvent.RISK_TRADED), true);
        assertThat(risk.inFlight()).isZero();
        answers.read(TestRfqEvent.of(RfqEvent.TRADE_EXECUTED), true);
        assertThat(queue.taken()).as("no other event is answered").hasSize(1);
    }

    @Test
    @DisplayName("a passed check ended otherwise than traded releases its trade in flight too")
    void aPassedCheckEndedOtherwiseReleasesItsTradeInFlight() {
        answers.read(check(1L), true);
        answers.read(check(2L), true);
        assertThat(risk.inFlight()).as("both passed").isEqualTo(2);

        answers.read(resolved(1L, RfqEvent.RISK_REFUSED), true); // the engine's timeout came before the pass
        assertThat(risk.inFlight()).isEqualTo(1);
        answers.read(resolved(2L, RfqEvent.RISK_ENDED), true); // a start under END ended the RFQ
        assertThat(risk.inFlight()).isZero();
        answers.read(resolved(2L, RfqEvent.RISK_ENDED), true);
        assertThat(risk.inFlight()).as("released once").isZero();
    }

    @Test
    @DisplayName("each refusal is answered with its verdict and text")
    void eachRefusalIsAnswered() {
        killSwitch.blockSession(REQ_SESSION);
        answers.read(check(1L), true);
        assertThat(lastAnswer().riskVerdict()).isEqualTo(RfqCommand.RISK_REQUESTER_BLOCKED);
        assertThat(lastAnswer().riskText()).isEqualTo("Kill switch active");
        killSwitch.unblockSession(REQ_SESSION);

        account(REQ_ACCOUNT, REQ_FIRM, NotionalBasis.DEFAULT.notional(QTY, PRICE) - 1);
        answers.read(check(2L), true);
        assertThat(lastAnswer().riskVerdict()).isEqualTo(RfqCommand.RISK_REQUESTER_LIMIT);
        assertThat(lastAnswer().riskText()).isEqualTo(PreTradeValidator.ORDER_NOTIONAL_EXCEEDED);

        account(REQ_ACCOUNT, REQ_FIRM, 0L);
        account(DEALER_ACCOUNT, DEALER_FIRM, NotionalBasis.DEFAULT.notional(QTY, PRICE) - 1);
        answers.read(check(3L), true);
        assertThat(lastAnswer().riskVerdict()).isEqualTo(RfqCommand.RISK_DEALER_LIMIT);
        assertThat(lastAnswer().riskText()).isEqualTo(RfqRiskCheck.DEALER_LIMIT_TEXT);
        assertThat(risk.inFlight()).as("nothing passed").isZero();
        answers.read(resolved(3L, RfqEvent.RISK_REFUSED), true);
        assertThat(risk.inFlight()).isZero();
    }

    @Test
    @DisplayName("a blocked dealer is answered with the scope the block names")
    void aBlockedDealerIsAnsweredWithItsScope() {
        killSwitch.blockSession(DEALER_SESSION);
        answers.read(check(1L), true);
        assertThat(lastAnswer().riskVerdict()).isEqualTo(RfqCommand.RISK_DEALER_BLOCKED);
        assertThat(lastAnswer().riskText()).isEqualTo(RfqRiskCheck.DEALER_BLOCKED_TEXT);
        assertThat(lastAnswer().blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_PARTICIPANT);
        assertThat(lastAnswer().blockedScopeId()).as("the dealer's participant number").isEqualTo(DEALER);
        killSwitch.unblockSession(DEALER_SESSION);

        killSwitch.blockFirm(DEALER_FIRM);
        answers.read(check(2L), true);
        assertThat(lastAnswer().blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_FIRM);
        assertThat(lastAnswer().blockedScopeId()).isEqualTo(DEALER_FIRM);
        killSwitch.unblockFirm(DEALER_FIRM);

        killSwitch.blockAccount(DEALER_ACCOUNT);
        answers.read(check(3L), true);
        assertThat(lastAnswer().blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_ACCOUNT);
        assertThat(lastAnswer().blockedScopeId()).isEqualTo(DEALER_ACCOUNT);
    }

    @Test
    @DisplayName("a party the gateway has no session for is checked without one")
    void aPartyWithNoSessionIsCheckedWithoutOne() {
        RfqRiskAnswers unknown = new RfqRiskAnswers(risk, new RfqCommandOutbox(queue), new RfqIds(4),
                compId -> -1);
        killSwitch.blockSession(DEALER_SESSION);
        unknown.read(check(9L), true);
        assertThat(lastAnswer().riskVerdict()).as("no session, no session block").isEqualTo(RfqCommand.RISK_PASS);
    }

    @Test
    @DisplayName("a full engine queue keeps the answer and the reading goes on: no wait (Topology A)")
    void aFullQueueKeepsTheAnswerWithoutWaiting() {
        BoundedRfqTransport full = new BoundedRfqTransport(0);
        RfqCommandOutbox outbox = new RfqCommandOutbox(full);
        RfqRiskAnswers kept = new RfqRiskAnswers(risk, outbox, ids, compId -> -1);
        for (long checkId = 1; checkId <= 3; checkId++) {
            kept.read(check(checkId), true); // returns at once
        }
        assertThat(kept.outbox()).isSameAs(outbox);
        assertThat(outbox.keptNow()).isEqualTo(3);
        assertThat(full.taken()).isEmpty();

        full.room(10);
        assertThat(outbox.flush()).isTrue();
        assertThat(full.taken()).extracting(RfqCommand::checkId).containsExactly(1L, 2L, 3L);
    }

    @Test
    @DisplayName("at start-up a check is answered only if no RISK_RESOLVED has followed by the end")
    void atStartUpOnlyUnresolvedChecksAreAnswered() {
        answers.read(check(1L), false);
        answers.read(check(2L), false);
        answers.read(resolved(1L, RfqEvent.RISK_ENDED), false);
        assertThat(queue.taken()).as("nothing answered while the last run's events are read").isEmpty();

        answers.answerWaiting();
        assertThat(queue.taken()).extracting(RfqCommand::checkId).containsExactly(2L);
        answers.answerWaiting();
        assertThat(queue.taken()).hasSize(1);
    }

    @Test
    @DisplayName("an answer is dropped, with a warning, where RFQ is not wired")
    void anAnswerWithoutRfq() {
        RfqRiskAnswers none = new RfqRiskAnswers(risk, new RfqCommandOutbox(null), ids, compId -> -1);
        none.read(check(1L), true);
        assertThat(none.answered()).isEqualTo(1);
    }

    @Test
    @DisplayName("T-0614: with several gateways, each answers the legs of its own participants only, the requester's "
            + "in the requester's order")
    void eachGatewayAnswersItsOwnLegs() {
        answers.read(check(1L), true);
        assertThat(lastAnswer().riskLegs()).as("one gateway: both legs").isEqualTo(RfqCommand.RISK_LEGS_BOTH);

        answers.setOwnCompIds("REQ1"::equals);
        killSwitch.blockSession(DEALER_SESSION);
        answers.read(check(2L), true);
        assertThat(lastAnswer().riskLegs()).isEqualTo(RfqCommand.RISK_LEG_REQUESTER);
        assertThat(lastAnswer().riskVerdict()).as("the dealer's block is its own gateway's to answer")
                .isEqualTo(RfqCommand.RISK_PASS);

        answers.setOwnCompIds("DLR1"::equals);
        answers.read(check(3L), true);
        assertThat(lastAnswer().riskLegs()).isEqualTo(RfqCommand.RISK_LEG_DEALER);
        assertThat(lastAnswer().riskVerdict()).isEqualTo(RfqCommand.RISK_DEALER_BLOCKED);
        assertThat(lastAnswer().blockedScopeKind()).isEqualTo(RfqCommand.BLOCKED_SCOPE_PARTICIPANT);
        killSwitch.unblockSession(DEALER_SESSION);

        int before = queue.taken().size();
        answers.setOwnCompIds(compId -> false);
        answers.read(check(4L), true);
        assertThat(queue.taken()).as("neither leg is this gateway's").hasSize(before);
    }
}
