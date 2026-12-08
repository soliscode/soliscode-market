/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.market.api.RfqCommand;
import com.soliscode.market.api.RfqCommandType;
import com.soliscode.market.api.RfqEvent;

/// ADR 065 (T-0310, section 6): the requester's gateway answers the RFQ engine's risk checks. The RFQ response
/// poller hands it each `RISK_CHECK` and `RISK_RESOLVED` it reads: a check is answered with
/// [RfqPreTradeRisk] (both legs, the parties' sessions found from their CompIDs) by a `RISK_ANSWER` command,
/// kept for a full queue and offered again ([RfqCommandOutbox]), never blocking: in Topology A the
/// in-memory journal's writer waits only on the poller, so the poller must keep reading. A passed trade
/// counts in flight under its check id until its `RISK_RESOLVED`.
///
/// At start-up the poller reads the last run's events before logons are taken; the checks it reads then
/// are answered only if no `RISK_RESOLVED` has followed by the end ([#answerWaiting]): every check of an
/// earlier run is resolved by the start.
///
/// Thread safety: the RFQ response poller's thread only.
public final class RfqRiskAnswers {

    private static final Logger LOG = LoggerFactory.getLogger(RfqRiskAnswers.class);

    /// A check as the engine asked it (copied: the journal's events are flyweights).
    private record Ask(long checkId, int instrumentId, long price, int side, long quantity, int requester,
                       int requesterFirm, int requesterAccount, int dealer, int dealerFirm, int dealerAccount) {

        static Ask of(final RfqEvent e) {
            return new Ask(e.checkId(), e.instrumentId(), e.price(), e.side(), e.quantity(), e.participantId(),
                    e.firmId(), e.accountId(), e.counterpartyId(), e.counterpartyFirmId(), e.counterpartyAccountId());
        }
    }

    private final RfqPreTradeRisk risk;
    private final RfqCommandOutbox outbox;
    private final RfqIds ids;
    private final ToIntFunction<String> sessionOfCompId;
    /// T-0614 (ADR 066, section 5): whether a CompID's session is this gateway's; `null` in a venue of one
    /// gateway, where every leg is this gateway's.
    private @Nullable Predicate<String> ownCompId;
    private final Map<Long, Ask> waiting = new LinkedHashMap<>();
    private long answered;

    /// Creates the answers.
    ///
    /// @param riskArg the checks of both legs
    /// @param outboxArg the poller's outbox to the engine
    /// @param idsArg the participants' CompIDs, from the journal
    /// @param sessionOfCompIdArg a CompID's live session id, or less than 1 when it has none
    public RfqRiskAnswers(final RfqPreTradeRisk riskArg, final RfqCommandOutbox outboxArg, final RfqIds idsArg,
                          final ToIntFunction<String> sessionOfCompIdArg) {
        this.risk = riskArg;
        this.outbox = outboxArg;
        this.ids = idsArg;
        this.sessionOfCompId = sessionOfCompIdArg;
    }

    /// T-0614 (ADR 066, section 5): this gateway answers the legs of its own participants only: those whose
    /// sessions reference data assigns to it.
    ///
    /// @param ownCompIdArg whether a CompID's session is this gateway's; `null` for a single gateway
    public void setOwnCompIds(final @Nullable Predicate<String> ownCompIdArg) {
        this.ownCompId = ownCompIdArg;
    }

    /// The poller's outbox to the engine, which it offers again at each pass.
    ///
    /// @return the outbox
    public RfqCommandOutbox outbox() {
        return outbox;
    }

    /// An event read from the journal: a check answered (or, at start-up, kept until the end), a check
    /// resolved released from the trades in flight; any other event is passed over.
    ///
    /// @param event the event
    /// @param answerNow `false` at start-up, while the last run's events are read
    public void read(final RfqEvent event, final boolean answerNow) {
        if (event.eventType() == RfqEvent.RISK_CHECK) {
            Ask ask = Ask.of(event);
            if (answerNow) {
                answer(ask);
            } else {
                waiting.put(ask.checkId(), ask);
            }
        } else if (event.eventType() == RfqEvent.RISK_RESOLVED) {
            waiting.remove(event.checkId());
            risk.settled(event.checkId());
        }
    }

    /// At the end of the start-up's reading: the checks no `RISK_RESOLVED` followed, answered now.
    public void answerWaiting() {
        for (final Ask ask : waiting.values()) {
            answer(ask);
        }
        waiting.clear();
    }

    /// How many checks have been answered; for tests and monitoring.
    ///
    /// @return the count
    public long answered() {
        return answered;
    }

    private void answer(final Ask a) {
        int legs = (owns(a.requester()) ? RfqCommand.RISK_LEG_REQUESTER : 0)
                | (owns(a.dealer()) ? RfqCommand.RISK_LEG_DEALER : 0);
        if (legs == 0) {
            return; // T-0614: another gateway's participants: their gateways answer
        }
        int verdict = verdict(a, legs);
        MutableRfqCommand cmd = new MutableRfqCommand().commandType(RfqCommandType.RISK_ANSWER.wireValue())
                .riskAnswer(a.checkId(), verdict, verdict == RfqCommand.RISK_PASS ? "" : risk.refusal())
                .riskLegs(legs);
        if (verdict == RfqCommand.RISK_PASS) {
            risk.executing(a.checkId(), a.instrumentId(), a.requesterAccount(), a.side(), a.dealerAccount(),
                    a.price(), a.quantity());
        } else if (verdict == RfqCommand.RISK_DEALER_BLOCKED) {
            int kind = risk.blockedScopeKind();
            cmd.blockedScope(kind, kind == RfqCommand.BLOCKED_SCOPE_PARTICIPANT ? a.dealer() : risk.blockedScopeId());
        }
        answered++;
        if (!outbox.send(cmd)) {
            LOG.warn("RFQ risk check {} not answered: the RFQ engine is not wired", a.checkId());
        }
    }

    /// The verdict on the legs this gateway answers: both in the order of [RfqPreTradeRisk#check], or one.
    private int verdict(final Ask a, final int legs) {
        if (legs == RfqCommand.RISK_LEGS_BOTH) {
            return risk.check(a.instrumentId(), sessionOf(a.requester()), a.requesterFirm(), a.requesterAccount(),
                    a.side(), sessionOf(a.dealer()), a.dealerFirm(), a.dealerAccount(), a.price(), a.quantity());
        }
        if (legs == RfqCommand.RISK_LEG_REQUESTER) {
            return risk.checkRequester(a.instrumentId(), sessionOf(a.requester()), a.requesterFirm(),
                    a.requesterAccount(), a.side(), a.price(), a.quantity());
        }
        return risk.checkDealer(a.instrumentId(), sessionOf(a.dealer()), a.dealerFirm(), a.dealerAccount(), a.side(),
                a.price(), a.quantity());
    }

    /// Whether a participant is this gateway's, by its CompID: every one in a venue of one gateway; else one
    /// with no CompID known is not.
    private boolean owns(final int participant) {
        Predicate<String> own = ownCompId;
        if (own == null) {
            return true;
        }
        @Nullable String compId = ids.compIdOf(participant);
        return compId != null && own.test(compId);
    }

    /// The live session of a participant, by its CompID; [RfqPreTradeRisk#NO_SESSION] when it has none.
    private int sessionOf(final int participant) {
        @Nullable String compId = ids.compIdOf(participant);
        return compId == null ? RfqPreTradeRisk.NO_SESSION
                : Math.max(RfqPreTradeRisk.NO_SESSION, sessionOfCompId.applyAsInt(compId));
    }
}
