/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.soliscode.market.api.RfqEvent;
import com.soliscode.market.session.fixoe.plugins.fix44standard.Fix44OeStandardPlugin;

import uk.co.real_logic.artio.builder.Encoder;
import uk.co.real_logic.artio.session.CompositeKey;
import uk.co.real_logic.artio.session.Session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/// T-0313 (RQ-13, Feature 011 design "Disclosure models", "On the wire"): the RFQ response poller names
/// the counterparty an event carries in Parties (453): PartyID the firm id (or the CompID of a session
/// with no firm), PartyIDSource D, PartyRole 35 for the dealer to the requester, 13 for the requester
/// on the invitation and its restatement, 17 for the requester on the dealer's fill; none at 0.
@Tag("unit")
class ArtioRfqResponsePollerPartiesTest {

    private static final int REQUESTER_SESSION = 42;
    private static final int DEALER_SESSION = 7;
    private static final int UNKNOWN_PARTICIPANT = 99;

    private final RfqIds ids = new RfqIds(4);
    private final RfqIdsSeed seed = new RfqIdsSeed(ids);
    private final long rfqId = seed.openRfq(REQUESTER_SESSION, "MY-QR", 1, 0, "REQ1");
    /// ADR 065: the participants numbered by the session ids the test uses for them, as the journal names them.
    private final int requester = REQUESTER_SESSION;
    private final int dealer = DEALER_SESSION;
    private final int lone = 5;
    private final long quoteId = seed.newQuote("DLR2", DEALER_SESSION, "DLR-Q", rfqId);

    {
        seed.participant(lone, "LONE");
    }

    private ArtioRfqResponsePoller poller(final QueueRfqEventReader queue, final Map<Integer, Session> sessions) {
        ArtioRfqResponsePoller poller = new ArtioRfqResponsePoller(queue, sessions, new SessionRegistry(),
                new OeOutboundSender(new Fix44OeStandardPlugin()));
        poller.setRfqIds(ids);
        poller.setFirms(compId -> switch (compId) {
            case "REQ1" -> 1;
            case "DLR2" -> 2;
            default -> 0;
        });
        return poller;
    }

    private ArtioRfqResponsePoller poller() {
        return poller(new QueueRfqEventReader(), Map.of());
    }

    private static String fix(final Encoder encoder) {
        return ArtioOutboundTestSupport.encode(encoder).toString();
    }

    private static RfqEvent event(final int type, final int target, final long rfq, final long quote,
            final int counterparty) {
        return new RfqEvent() {
            @Override public int eventType()       { return type; }
            @Override public int targetSessionId() { return target; }
            @Override public int participantId()   { return target; }
            @Override public int status()          { return 0; }
            @Override public long rfqId()          { return rfq; }
            @Override public long quoteId()        { return quote; }
            @Override public int instrumentId()    { return 1; }
            @Override public int side()            { return 0; }
            @Override public long price()          { return 100_000_000_000L; }
            @Override public long quantity()       { return 50L; }
            @Override public long bidSize()        { return 50L; }
            @Override public int quoteType()       { return 1; }
            @Override public int counterpartyId()  { return counterparty; }
        };
    }

    private static String party(final String id, final int role) {
        return "453=1\u0001448=" + id + "\u0001447=D\u0001452=" + role + "\u0001";
    }

    @Test
    @DisplayName("a quote shown names the dealer firm as liquidity provider")
    void aQuoteShownNamesTheDealerFirmAsLiquidityProvider() {
        String quote = fix(poller().buildPresentedQuote(
                event(RfqEvent.QUOTE_PRESENTED, REQUESTER_SESSION, rfqId, quoteId, dealer)));

        assertThat(quote).contains(party("2", 35));
    }

    @Test
    @DisplayName("the invitation names the requester firm as order origination firm in its entry")
    void theInvitationNamesTheRequesterFirmAsOrderOriginationFirmInItsEntry() {
        String invitation = fix(poller().buildInvitation(
                event(RfqEvent.INVITATION, DEALER_SESSION, rfqId, 0L, requester)));

        assertThat(invitation).contains("146=1\u0001", party("1", 13));
        assertThat(invitation.indexOf("453=")).isGreaterThan(invitation.indexOf("146="));
    }

    @Test
    @DisplayName("the fills name the dealer to the requester and the requester to the dealer as contra firm")
    void theFillsNameTheDealerToTheRequesterAndTheRequesterToTheDealerAsContraFirm() {
        ArtioRfqResponsePoller poller = poller();

        assertThat(fix(poller.buildTradeExecuted(
                event(RfqEvent.TRADE_EXECUTED, REQUESTER_SESSION, rfqId, quoteId, dealer)))).contains(party("2", 35));
        assertThat(fix(poller.buildTradeExecuted(
                event(RfqEvent.TRADE_EXECUTED, DEALER_SESSION, rfqId, quoteId, requester))))
                .contains(party("1", 17));
    }

    @Test
    @DisplayName("a status answer names the dealer to the requester and the requester to a dealer")
    void aStatusAnswerNamesTheDealerToTheRequesterAndTheRequesterToADealer() {
        ArtioRfqResponsePoller poller = poller();

        assertThat(fix(poller.buildStatusReport(
                event(RfqEvent.STATUS_REPORT, REQUESTER_SESSION, rfqId, quoteId, dealer), "REQ1")))
                .contains(party("2", 35));
        assertThat(fix(poller.buildStatusReport(
                event(RfqEvent.STATUS_REPORT, DEALER_SESSION, rfqId, 0L, requester), "DLR2")))
                .contains(party("1", 13));
    }

    @Test
    @DisplayName("a session with no firm is named by its comp id")
    void aSessionWithNoFirmIsNamedByItsCompId() {
        String quote = fix(poller().buildPresentedQuote(
                event(RfqEvent.QUOTE_PRESENTED, REQUESTER_SESSION, rfqId, quoteId, lone)));

        assertThat(quote).contains(party("LONE", 35));
    }

    @Test
    @DisplayName("no counterparty and an unknown one name no one")
    void noCounterpartyAndAnUnknownOneNameNoOne() {
        ArtioRfqResponsePoller poller = poller();

        assertThat(fix(poller.buildPresentedQuote(
                event(RfqEvent.QUOTE_PRESENTED, REQUESTER_SESSION, rfqId, quoteId, 0)))).doesNotContain("453=");
        assertThat(fix(poller.buildTradeExecuted(
                event(RfqEvent.TRADE_EXECUTED, DEALER_SESSION, rfqId, quoteId, 0)))).doesNotContain("453=");
        assertThat(fix(poller.buildInvitation(
                event(RfqEvent.INVITATION, DEALER_SESSION, rfqId, 0L, UNKNOWN_PARTICIPANT)))).doesNotContain("453=");
    }

    @Test
    @DisplayName("a fill held for an away dealer names the requester when it is sent")
    void aFillHeldForAnAwayDealerNamesTheRequesterWhenItIsSent() {
        QueueRfqEventReader queue = new QueueRfqEventReader();
        Map<Integer, Session> sessions = new HashMap<>();
        ArtioRfqResponsePoller poller = poller(queue, sessions);

        queue.offer(event(RfqEvent.TRADE_EXECUTED, DEALER_SESSION, rfqId, quoteId, requester));
        poller.drainAll();
        Session back = session();
        sessions.put(DEALER_SESSION, back);
        poller.retryPending();

        ArgumentCaptor<Encoder> sent = ArgumentCaptor.forClass(Encoder.class);
        verify(back).trySend(sent.capture());
        assertThat(fix(sent.getValue())).contains(party("1", 17));
    }

    private static Session session() {
        Session s = mock(Session.class);
        CompositeKey key = mock(CompositeKey.class);
        when(key.localCompId()).thenReturn("MARKET");
        when(key.remoteCompId()).thenReturn("DLR2");
        when(s.compositeKey()).thenReturn(key);
        when(s.trySend(any(Encoder.class))).thenReturn(100L);
        return s;
    }
}
