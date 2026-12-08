/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.session;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.RfqEvent;

import static org.assertj.core.api.Assertions.assertThat;

/// ADR 065 (T-0310, section 4): [RfqIds] built from the journal's records and events, and the ids each
/// session has sent.
@Tag("unit")
class RfqIdsTest {

    private static final int REQ = 1;
    private static final int DEALER = 2;

    private final RfqIds ids = new RfqIds(100);

    RfqIdsTest() {
        ids.onJournaled(TestRfqEvent.participant(REQ, "REQ1"));
        ids.onJournaled(TestRfqEvent.participant(DEALER, "DLR1"));
    }

    private static TestRfqEvent invitation(final long rfqId, final int instrument, final int side) {
        return TestRfqEvent.of(RfqEvent.INVITATION).participant(DEALER).rfq(rfqId).instrument(instrument).side(side);
    }

    private static TestRfqEvent accepted(final long rfqId, final int instrument) {
        return TestRfqEvent.of(RfqEvent.REQUEST_ACCEPTED).participant(REQ).rfq(rfqId).instrument(instrument);
    }

    @Test
    @DisplayName("a participant's CompID comes from its PARTICIPANT record")
    void aParticipantsCompIdComesFromItsRecord() {
        assertThat(ids.compIdOf(REQ)).isEqualTo("REQ1");
        assertThat(ids.compIdOf(DEALER)).isEqualTo("DLR1");
        assertThat(ids.compIdOf(3)).isNull();
        assertThat(ids.compIdOf(0)).isNull();
    }

    @Test
    @DisplayName("a request's context names its requester and QuoteReqID; the invitation states its side")
    void aRequestsContextNamesItsRequester() {
        ids.onJournaled(TestRfqEvent.request(REQ, "QR-1", 7));
        ids.onJournaled(accepted(7, 5));
        RfqIds.Rfq rfq = ids.rfq(7);
        assertThat(rfq).isNotNull();
        assertThat(rfq.quoteReqId()).isEqualTo("QR-1");
        assertThat(rfq.requesterCompId()).isEqualTo("REQ1");
        assertThat(rfq.instrumentId()).isEqualTo(5);
        assertThat(rfq.side()).as("the acknowledgement does not state the request's side").isEqualTo(2);
        assertThat(rfq.isRequester(REQ)).isTrue();
        assertThat(rfq.isRequester(DEALER)).isFalse();
        assertThat(rfq.listId()).isZero();

        ids.onJournaled(invitation(7, 5, 1));
        assertThat(ids.rfq(7).side()).isEqualTo(1);
        assertThat(ids.dealerRfq("R7")).isNotNull();
        assertThat(ids.dealerRfq("R8")).isNull();
        assertThat(ids.dealerRfq("X7")).isNull();
        assertThat(ids.requesterRfq("REQ1", "QR-1")).isNotNull();
        assertThat(ids.requesterRfq("DLR1", "QR-1")).isNull();
        assertThat(ids.dealerQuoteReqId(7)).isEqualTo("R7");
        assertThat(ids.venueIdOf(7)).isEqualTo("R7");
        assertThat(ids.latestRfqId()).isEqualTo(7);
    }

    @Test
    @DisplayName("an RFQ not yet named by an event is known from its request")
    void anRfqNotYetNamedByAnEventIsKnownFromItsRequest() {
        ids.onJournaled(TestRfqEvent.request(REQ, "QR-2", 3));
        RfqIds.Rfq rfq = ids.rfq(3);
        assertThat(rfq).isNotNull();
        assertThat(rfq.instrumentId()).isZero();
        assertThat(ids.dealerRfq("R3")).as("a dealer names only what it was invited to").isNull();
        assertThat(ids.rfq(0)).isNull();
        assertThat(ids.rfq(2)).as("before every request").isNull();
    }

    @Test
    @DisplayName("a list's lines are the RFQ ids after its own, each learnt from its events")
    void aListsLinesAreTheRfqIdsAfterItsOwn() {
        ids.onJournaled(TestRfqEvent.request(REQ, "LIST-1", 10));
        ids.onJournaled(accepted(11, 1));
        ids.onJournaled(accepted(12, 2));
        ids.onJournaled(TestRfqEvent.request(REQ, "QR-3", 13));
        ids.onJournaled(accepted(13, 3));

        RfqIds.RfqList list = ids.requesterList("REQ1", "LIST-1");
        assertThat(list).isNotNull();
        assertThat(list.listId()).isEqualTo(10);
        assertThat(list.lineCount()).isEqualTo(2);
        assertThat(list.lineOn(2)).isEqualTo(12);
        assertThat(list.lineOn(3)).isZero();
        assertThat(list.requesterCompId()).isEqualTo("REQ1");
        assertThat(list.requesterParticipantId()).isEqualTo(REQ);
        assertThat(list.quoteReqId()).isEqualTo("LIST-1");
        assertThat(ids.rfq(12).listId()).isEqualTo(10);
        assertThat(ids.rfq(13).listId()).as("a request of its own").isZero();
        assertThat(ids.requesterRfq("REQ1", "LIST-1")).as("a list's QuoteReqID names no single RFQ").isNull();
        assertThat(ids.venueIdOf(10)).isEqualTo("L10");
        assertThat(ids.dealerList("L10")).isSameAs(list);
        assertThat(ids.list(0)).isNull();
    }

    @Test
    @DisplayName("a grouped invitation shows the list was invited whole, whatever the setting is now")
    void aGroupedInvitationShowsTheListWasInvitedWhole() {
        ids.setWholeListInvitation(false);
        ids.onJournaled(TestRfqEvent.request(REQ, "LIST-2", 20));
        ids.onJournaled(accepted(21, 1));
        assertThat(ids.dealerQuoteReqId(21)).as("by the setting, until an invitation").isEqualTo("R21");
        ids.onJournaled(invitation(21, 1, 0).group(0, 2));
        ids.onJournaled(invitation(22, 2, 1).group(1, 2));
        assertThat(ids.dealerQuoteReqId(21)).isEqualTo("L20");
        assertThat(ids.dealerQuoteReqId(22)).isEqualTo("L20");
        assertThat(ids.list(20).lineCount()).isEqualTo(2);

        ids.setWholeListInvitation(true);
        ids.onJournaled(TestRfqEvent.request(REQ, "LIST-3", 30));
        ids.onJournaled(invitation(31, 1, 0));
        assertThat(ids.dealerQuoteReqId(31)).as("an invitation of its own: per line").isEqualTo("R31");
    }

    @Test
    @DisplayName("a dealer's quote is found by its own QuoteID, across its logons, and by the venue's")
    void aDealersQuoteIsFoundByItsOwnQuoteId() {
        ids.onJournaled(TestRfqEvent.request(REQ, "QR-4", 4));
        ids.onJournaled(TestRfqEvent.quote(DEALER, "DQ-1", 9, 4));
        RfqIds.Quote quote = ids.dealerQuote("DLR1", "DQ-1");
        assertThat(quote).isNotNull();
        assertThat(quote.quoteId()).isEqualTo(9);
        assertThat(quote.rfqId()).isEqualTo(4);
        assertThat(ids.quote(9)).isEqualTo(quote);
        assertThat(ids.venueQuote("Q9")).isEqualTo(quote);
        assertThat(ids.venueQuote("Q10")).isNull();
        assertThat(ids.requesterQuote(4, "Q9")).isEqualTo(quote);
        assertThat(ids.requesterQuote(5, "Q9")).as("on another RFQ").isNull();
        assertThat(ids.requesterQuote(4, "DQ-1")).as("the dealer's own id names nothing to the requester").isNull();
        assertThat(ids.dealerQuote("REQ1", "DQ-1")).isNull();
    }

    @Test
    @DisplayName("acceptances and status requests are echoed by the engine's reference")
    void acceptancesAndStatusRequestsAreEchoedByReference() {
        ids.onJournaled(TestRfqEvent.response(REQ, "HIT-1", 3, 4));
        ids.onJournaled(TestRfqEvent.statusRequest(DEALER, "SR-1", 4));
        ids.onJournaled(TestRfqEvent.statusNamed(DEALER, "DQ-X", 4));
        assertThat(ids.response(3)).isEqualTo("HIT-1");
        assertThat(ids.response(0)).isNull();
        assertThat(ids.statusRequest(4)).isEqualTo("SR-1");
        assertThat(ids.statusRequest(0)).isNull();
        assertThat(ids.statusRequestQuoteId(4)).isEqualTo("DQ-X");
        assertThat(ids.statusRequestQuoteId(5)).isNull();
    }

    @Test
    @DisplayName("each status request's named quote id is echoed by its own reference, whatever its status req id")
    void eachStatusRequestsNamedQuoteIdIsEchoedByItsOwnReference() {
        ids.onJournaled(TestRfqEvent.statusRequest(DEALER, "SR-1", 4));
        ids.onJournaled(TestRfqEvent.statusNamed(DEALER, "DQ-X", 4));
        ids.onJournaled(TestRfqEvent.statusRequest(DEALER, "SR-1", 5));
        ids.onJournaled(TestRfqEvent.statusNamed(DEALER, "DQ-Y", 5));
        ids.onJournaled(TestRfqEvent.statusRequest(DEALER, "SR-1", 6));
        assertThat(ids.statusRequestQuoteId(4)).isEqualTo("DQ-X");
        assertThat(ids.statusRequestQuoteId(5)).isEqualTo("DQ-Y");
        assertThat(ids.statusRequestQuoteId(6)).as("it named none").isNull();
        ids.onJournaled(TestRfqEvent.statusNamed(DEALER, "DQ-Z", 6 + RfqIds.STATUS_REQUESTS_KEPT));
        assertThat(ids.statusRequestQuoteId(4)).as("forgotten by age").isNull();
    }

    @Test
    @DisplayName("responses and status requests share the engine's references, and the oldest of each are forgotten")
    void responsesAndStatusRequestsInterleavedAreForgottenByAge() {
        ids.onJournaled(TestRfqEvent.response(REQ, "HIT-OLD", 1, 4));
        ids.onJournaled(TestRfqEvent.statusRequest(DEALER, "SR-OLD", 2));
        long statusAt = 2 + RfqIds.STATUS_REQUESTS_KEPT;
        ids.onJournaled(TestRfqEvent.response(REQ, "HIT-MID", statusAt, 4));
        ids.onJournaled(TestRfqEvent.statusRequest(DEALER, "SR-NEW", statusAt + 1));
        assertThat(ids.statusRequest(2)).as("passed by a response at its exact distance, then a later request")
            .isNull();
        assertThat(ids.statusRequest(statusAt + 1)).isEqualTo("SR-NEW");
        long responseAt = 1 + RfqIds.RESPONSES_KEPT;
        ids.onJournaled(TestRfqEvent.statusRequest(DEALER, "SR-AT", responseAt));
        ids.onJournaled(TestRfqEvent.response(REQ, "HIT-NEW", responseAt + 1, 4));
        assertThat(ids.response(1)).as("passed by a status request at its exact distance, then a later response")
            .isNull();
        assertThat(ids.response(statusAt)).isEqualTo("HIT-MID");
        assertThat(ids.response(responseAt + 1)).isEqualTo("HIT-NEW");
    }

    @Test
    @DisplayName("a refused command's id serves the refusals that follow it, to its sender, and nothing after")
    void aRefusedCommandsIdServesTheRefusalsThatFollowIt() {
        ids.onJournaled(TestRfqEvent.context(REQ, RfqEvent.CLIENT_ID_QUOTE_REQ_ID, "QR-DUP", 0, 0));
        assertThat(ids.refusedClientId(REQ, RfqEvent.CLIENT_ID_QUOTE_REQ_ID)).isEqualTo("QR-DUP");
        assertThat(ids.refusedClientId(DEALER, RfqEvent.CLIENT_ID_QUOTE_REQ_ID)).isNull();
        assertThat(ids.refusedClientId(REQ, RfqEvent.CLIENT_ID_QUOTE_ID)).isNull();
        ids.onJournaled(TestRfqEvent.of(RfqEvent.REQUEST_REJECTED).participant(REQ).rfq(0));
        ids.onJournaled(TestRfqEvent.of(RfqEvent.REQUEST_REJECTED).participant(REQ).rfq(0));
        assertThat(ids.refusedClientId(REQ, RfqEvent.CLIENT_ID_QUOTE_REQ_ID)).as("a list's refusals").isNotNull();
        ids.onJournaled(accepted(1, 1));
        assertThat(ids.refusedClientId(REQ, RfqEvent.CLIENT_ID_QUOTE_REQ_ID)).isNull();

        ids.onJournaled(TestRfqEvent.context(DEALER, RfqEvent.CLIENT_ID_QUOTE_ID, "DQ-DUP", 0, 4));
        ids.onJournaled(TestRfqEvent.request(REQ, "QR-5", 5));
        assertThat(ids.refusedClientId(DEALER, RfqEvent.CLIENT_ID_QUOTE_ID)).as("another context ends it").isNull();
    }

    @Test
    @DisplayName("the RFQs no longer remembered are forgotten with their lists, quotes and requests")
    void theOldestRfqsAreForgotten() {
        RfqIds small = new RfqIds(2);
        small.onJournaled(TestRfqEvent.participant(REQ, "REQ1"));
        small.onJournaled(TestRfqEvent.participant(DEALER, "DLR1"));
        small.onJournaled(TestRfqEvent.request(REQ, "QR-A", 1));
        small.onJournaled(accepted(1, 1));
        small.onJournaled(TestRfqEvent.quote(DEALER, "DQ-A", 1, 1));
        small.onJournaled(TestRfqEvent.request(REQ, "QR-B", 2));
        small.onJournaled(TestRfqEvent.request(REQ, "QR-C", 3));

        assertThat(small.rfq(1)).isNull();
        assertThat(small.requesterRfq("REQ1", "QR-A")).isNull();
        assertThat(small.dealerQuote("DLR1", "DQ-A")).isNull();
        assertThat(small.quote(1)).isNull();
        assertThat(small.rfq(2)).isNotNull();
        assertThat(small.rfq(3 + RfqIds.MAX_LIST_LINES + 1)).as("too far from any request").isNull();
    }

    @Test
    @DisplayName("an id a session sent is used in RFQ until its logon ends; a dealer's QuoteID while remembered")
    void anIdASessionSentIsUsedInRfq() {
        ids.sent(5, "QUOTE-JUST-SENT");
        ids.sent(5, "");
        assertThat(ids.isUsed(5, "DLR1", "QUOTE-JUST-SENT")).as("a ClOrdID equal to a QuoteID just sent").isTrue();
        assertThat(ids.isUsed(6, "DLR1", "QUOTE-JUST-SENT")).isFalse();
        ids.forgetSession(5);
        assertThat(ids.isUsed(5, "DLR1", "QUOTE-JUST-SENT")).isFalse();

        ids.onJournaled(TestRfqEvent.request(REQ, "QR-6", 6));
        ids.onJournaled(TestRfqEvent.quote(DEALER, "DQ-6", 6, 6));
        assertThat(ids.isUsed(7, "DLR1", "DQ-6")).as("read from the journal: any logon of the dealer's").isTrue();
        assertThat(ids.isUsed(7, "REQ1", "DQ-6")).isFalse();

        RfqIds one = new RfqIds(1);
        one.sent(1, "A");
        one.sent(1, "B");
        assertThat(one.isUsed(1, "X", "A")).as("as many as the remembered RFQs").isFalse();
        assertThat(one.isUsed(1, "X", "B")).isTrue();
    }

    @Test
    @DisplayName("a client's id longer than 64 characters or not ASCII cannot go to the engine")
    void aClientsIdTooLongOrNotAsciiIsRefused() {
        assertThat(RfqIds.clientIdRefusal("A".repeat(64), "QuoteReqID (131)")).isNull();
        assertThat(RfqIds.clientIdRefusal("A".repeat(65), "QuoteReqID (131)"))
                .isEqualTo("QuoteReqID (131) is longer than 64 characters");
        assertThat(RfqIds.clientIdRefusal("Qé", "QuoteID (117)")).isEqualTo("QuoteID (117) must be ASCII");
    }

    @Test
    @DisplayName("the venue's ids parse as their prefix and digits only")
    void theVenuesIdsParse() {
        assertThat(RfqIds.parse("R", "R12")).isEqualTo(12);
        assertThat(RfqIds.parse("R", "R")).isEqualTo(-1);
        assertThat(RfqIds.parse("R", "R1x")).isEqualTo(-1);
        assertThat(RfqIds.parse("R", "Q12")).isEqualTo(-1);
        assertThat(RfqIds.parse("R", "R99999999999999999999")).isEqualTo(-1);
        assertThat(RfqIds.venueRfqId(3)).isEqualTo("R3");
        assertThat(RfqIds.venueQuoteId(3)).isEqualTo("Q3");
        assertThat(RfqIds.venueListId(3)).isEqualTo("L3");
    }

    @Test
    @DisplayName("records and risk events change no RFQ")
    void recordsChangeNoRfq() {
        ids.onJournaled(TestRfqEvent.request(REQ, "QR-7", 7));
        for (final int type : new int[] {RfqEvent.ENDED_RECORD, RfqEvent.EOD_CUT, RfqEvent.BEST_EXECUTION,
                RfqEvent.WITHDRAWALS_DONE, RfqEvent.RISK_CHECK, RfqEvent.RISK_RESOLVED}) {
            ids.onJournaled(TestRfqEvent.of(type).rfq(7).instrument(4));
        }
        ids.onJournaled(TestRfqEvent.of(RfqEvent.QUOTE_STATUS).rfq(0).instrument(4));
        assertThat(ids.rfq(7).instrumentId()).isZero();
    }
}
