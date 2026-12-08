/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.rfq;

import java.lang.reflect.Proxy;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.rfq.RfqEngineTestSupport.TestRfqCommand;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310): the parts a replayable engine is built of: the replay's field comparison, the clients'
/// ids, and the entry's facts.
@Tag("unit")
class RfqReplayPartsTest {

    private static final List<String> FIELDS = List.of("eventType", "targetSessionId", "status", "rfqId", "quoteId",
        "instrumentId", "side", "text", "price", "quantity", "offerPrice", "bidSize", "offerSize", "expireTimeMs",
        "quoteType", "counterPrice", "requestRef", "participantId", "tradeId", "accountId", "transactTimeMs",
        "groupIndex", "groupSize", "counterpartyId", "checkId", "commandSeqNo", "venueId", "clientIdKind", "firmId",
        "counterpartySide", "counterpartyPrice", "counterpartyQuantity", "counterpartyFirmId",
        "counterpartyAccountId");

    /// An event whose every field is 1 ("a" for the text), but the one named, which is 2 ("b").
    private static RfqEvent eventWith(final String different) {
        return (RfqEvent) Proxy.newProxyInstance(RfqEvent.class.getClassLoader(), new Class<?>[] {RfqEvent.class},
            (proxy, method, args) -> {
                boolean other = method.getName().equals(different);
                Class<?> type = method.getReturnType();
                if (type == String.class) {
                    return other ? "b" : "a";
                }
                if (type == int.class) {
                    return other ? 2 : 1;
                }
                if (type == long.class) {
                    return other ? 2L : 1L;
                }
                return null;
            });
    }

    @Test
    @DisplayName("the field comparison tells every field apart")
    void theFieldComparisonTellsEveryFieldApart() {
        RfqEvent base = eventWith("");
        assertThat(RfqEventComparator.FIELDS.same(base, eventWith(""))).isTrue();
        for (final String field : FIELDS) {
            assertThat(RfqEventComparator.sameFields(base, eventWith(field))).as(field).isFalse();
        }
    }

    @Test
    @DisplayName("the clients ids are kept with their rfq and forgotten with it")
    void theClientsIdsAreKeptWithTheirRfqAndForgottenWithIt() {
        RfqClientIds ids = new RfqClientIds();
        ids.claimQuoteReqId(1, "R1", 1L);
        ids.claimQuoteReqId(1, "R2", 5L);
        ids.claimQuoteRespId(1, "A1", 1L);
        ids.claimQuoteId(7, "Q1", 1L, 10L);
        ids.claimQuoteId(7, "Q2", 5L, 11L);
        assertThat(ids.size()).isEqualTo(5);
        assertThat(ids.quoteIdUsed(7, 2, "Q1")).isTrue();
        assertThat(ids.quoteIdUsed(8, 1, "A1")).as("a QuoteRespID of the session").isTrue();
        assertThat(ids.quoteRespIdUsed(1, 7, "Q2")).as("a QuoteID of the participant").isTrue();
        assertThat(ids.quoteRespIdUsed(2, 8, "A1")).isFalse();

        ids.forgetUpTo(0L);
        assertThat(ids.size()).isEqualTo(5);
        ids.forgetUpTo(1L);
        assertThat(ids.size()).isEqualTo(2);
        assertThat(ids.quoteReqIdUsed(1, "R1")).isFalse();
        assertThat(ids.quoteReqIdUsed(1, "R2")).isTrue();
        assertThat(ids.quote(7, "Q2")).isEqualTo(new RfqClientIds.DealerQuote(5L, 11L));
        assertThat(ids.quote(9, "Q2")).isNull();

        ids.forgetSession(1);
        assertThat(ids.quoteReqIdUsed(1, "R2")).isFalse();
        ids.claimQuoteReqId(3, "R3", 6L);
        ids.clearSessions();
        assertThat(ids.size()).isEqualTo(1);
    }

    @Test
    @DisplayName("an entry without dealer firm facts takes a firm as dealing when a participant of it deals")
    void anEntryWithoutDealerFirmFactsTakesAFirmAsDealingWhenAParticipantOfItDeals() {
        RfqParticipants participants = new RfqParticipants();
        int dealer = participants.number("D");
        participants.logon(5, dealer, new RfqParticipants.Facts(50, true, 0));
        int requester = participants.number("R");
        participants.logon(6, requester, new RfqParticipants.Facts(60, false, 0));
        EntryPolicy policy = new EntryPolicy(participants);
        policy.set(new TestRfqCommand(), null);

        assertThat(policy.isDealerFirm(50)).isTrue();
        assertThat(policy.isDealerFirm(60)).as("its participant does not deal").isFalse();
        assertThat(policy.isDealerFirm(70)).as("no participant of it").isFalse();
        assertThat(policy.firmOf(dealer)).isEqualTo(50);
        assertThat(policy.mayAsk(60, 50)).as("unrestricted").isTrue();
        assertThat(participants.compIdOf(dealer)).isEqualTo("D");
        assertThat(participants.compIdOf(99)).isEmpty();
        assertThat(participants.factsOf(99)).isEqualTo(RfqParticipants.Facts.NONE);
        assertThat(participants.logoff(77)).isZero();
    }

    @Test
    @DisplayName("an entry's dealer firm facts and allowed firms decide who may be asked")
    void anEntrysDealerFirmFactsAndAllowedFirmsDecideWhoMayBeAsked() {
        EntryPolicy policy = new EntryPolicy(new RfqParticipants());
        TestRfqCommand entry = new TestRfqCommand();
        entry.dealerFirms.add(new int[] {50, 1, 0});
        entry.relationshipsRestricted = true;
        entry.allowedDealerFirms = new int[] {70};
        policy.set(entry, null);

        assertThat(policy.isDealerFirm(50)).isTrue();
        assertThat(policy.mayAsk(60, 50)).as("the firm's own fact").isFalse();
        assertThat(policy.mayAsk(60, 70)).as("allowed").isTrue();
        assertThat(policy.mayAsk(60, 80)).as("not allowed").isFalse();
        assertThat(policy.terms()).isSameAs(EntryPolicy.DEFAULT_TERMS);
    }
}
