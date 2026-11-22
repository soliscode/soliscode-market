/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteCancelEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0355 (RQ-21, Feature 011 Rule RF-LS, design "Lists") over the FIX wire, with
/// `market.rfq.list.invitation: WHOLE_LIST` (one QuoteRequest a dealer, QuoteReqID the list's id) and
/// `market.rfq.list.reject-mode: WHOLE_LIST` (a refused line refuses the list). Every message the
/// clients send is encoded with the standard FIX 4.4 dictionary.
///
/// Profile `topology-a-rfq-list`, as [RfqListSystemTest], with both modes set on the command line.
@Tag("system")
class RfqWholeListSystemTest extends RfqListSupport {

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue(new String[] {"topology-a", "topology-a-rfq-list"},
                "--market.rfq.list.invitation=WHOLE_LIST", "--market.rfq.list.reject-mode=WHOLE_LIST");
        logOnClients();
    }

    @AfterAll
    static void stopTheVenue() {
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
    }

    @Test
    @DisplayName("each dealer is invited once to the whole list and quotes and passes by the lists id")
    void eachDealerIsInvitedOnceToTheWholeListAndQuotesAndPassesByTheListsId() {
        String quoteReqId = id("WL");
        requester.send(list(quoteReqId, new Line("LISTA", '1', 100), new Line("LISTB", '2', 200),
                new Line("LISTC", '1', 300)));
        String lineA = awaitLineTaken(quoteReqId, "LISTA").getString(FixTags.QUOTE_ID);
        awaitLineTaken(quoteReqId, "LISTB");
        String lineC = awaitLineTaken(quoteReqId, "LISTC").getString(FixTags.QUOTE_ID);

        // One QuoteRequest a dealer: QuoteReqID the list's id, every line it is invited to.
        FixView invitation = awaitInvitation(dealer, "LISTA");
        String listId = invitation.getString(FixTags.QUOTE_REQ_ID);
        assertThat(listId).startsWith("L");
        assertThat(invitation.getString(146)).isEqualTo("3");
        assertThat(invitation.getAll(FixTags.SYMBOL)).containsExactly("LISTA", "LISTB", "LISTC");
        assertThat(invitation.getAll(54)).containsExactly("1", "2", "1");
        assertThat(invitation.getAll(38)).containsExactly("100", "200", "300");
        assertThat(all(dealer, "R", listId)).as("one invitation").hasSize(1);
        assertThat(awaitInvitation(otherDealer(), "LISTA").getString(FixTags.QUOTE_REQ_ID)).isEqualTo(listId);

        // A quote names the line by the list's id and its instrument; a pass names lines the same way.
        String quoteA = id("QA");
        dealer.send(lineQuote(listId, "LISTA", quoteA, 9, 10, 100));
        assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_ID, quoteA).getString(QUOTE_STATUS)).isEqualTo("0");
        dealer.send(linePass(listId, "LISTB", "LISTC"));
        otherDealer().send(linePass(listId, "LISTA", "LISTB", "LISTC"));
        String shownA = awaitShown(quoteReqId, "LISTA");

        // An instrument not on the list is refused.
        String stray = id("QX");
        dealer.send(lineQuote(listId, "LISTD", stray, 9, 10, 100));
        FixView strayAnswer = awaitWith(dealer, "AI", FixTags.QUOTE_ID, stray);
        assertThat(strayAnswer.getString(QUOTE_STATUS)).isEqualTo("5");
        assertThat(strayAnswer.getString(FixTags.TEXT)).isEqualTo("Instrument LISTD is not on list " + listId);

        // LISTB and LISTC: every dealer passed, each ends; the dealer is told about each line with the
        // list's id as QuoteReqID and the line's id as QuoteID.
        assertThat(awaitLine(requester, "AI", quoteReqId, "LISTC", "7").getString(FixTags.QUOTE_ID)).isEqualTo(lineC);

        // LISTA trades; the losing dealer, which passed, is not told again.
        String lift = id("LIFT");
        requester.send(accept(lift, shownA, "LISTA", '1', 100));
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, lift).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(awaitWith(dealer, "8", FixTags.CL_ORD_ID, quoteA).getString(FixTags.SYMBOL)).isEqualTo("LISTA");
        assertThat(lineA).startsWith("R");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a cancel all naming the lists id withdraws the dealers quotes on every line")
    void aCancelAllNamingTheListsIdWithdrawsTheDealersQuotesOnEveryLine() {
        String quoteReqId = id("WLX");
        requester.send(list(quoteReqId, new Line("LISTD", '1', 100), new Line("LISTE", '1', 100)));
        awaitLineTaken(quoteReqId, "LISTD");
        awaitLineTaken(quoteReqId, "LISTE");
        String listId = awaitInvitation(dealer, "LISTD").getString(FixTags.QUOTE_REQ_ID);
        String quoteD = id("QD");
        String quoteE = id("QE");
        dealer.send(lineQuote(listId, "LISTD", quoteD, 9, 10, 100));
        dealer.send(lineQuote(listId, "LISTE", quoteE, 9, 10, 100));
        String shownD = awaitShown(quoteReqId, "LISTD");
        String shownE = awaitShown(quoteReqId, "LISTE");

        QuoteCancelEncoder cancel = new QuoteCancelEncoder();
        cancel.quoteReqID(listId);
        cancel.quoteID("ALL");
        cancel.quoteCancelType(4);
        dealer.send(cancel);
        // The requester is told each quote was removed (QuoteStatus 6), line by line.
        assertThat(awaitQuoteStatusOf(requester, shownD, "6")).isNotNull();
        assertThat(awaitQuoteStatusOf(requester, shownE, "6")).isNotNull();
    }

    @Test
    @DisplayName("a refused line refuses the whole list as one quoterequestreject naming every line")
    void aRefusedLineRefusesTheWholeListAsOneQuoteRequestRejectNamingEveryLine() {
        // Refused by the engine: LISTNODLR's only dealer is logged off.
        String byEngine = id("WLE");
        requester.send(list(byEngine, new Line("LISTA", '1', 100), new Line("LISTNODLR", '1', 100)));
        FixView refused = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, byEngine);
        assertThat(refused.getString(REJECT_REASON)).as("No Market").isEqualTo("8");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Line 2: No eligible dealers for this instrument");
        assertThat(refused.getAll(FixTags.SYMBOL)).containsExactly("LISTA", "LISTNODLR");
        assertNone(requester, "AI", byEngine, 300);
        assertThat(all(dealer, "R", byEngine)).isEmpty();

        // Refused by the session layer: LISTORD takes no RFQs.
        String bySession = id("WLS");
        requester.send(list(bySession, new Line("LISTA", '1', 100), new Line("LISTB", '1', 100),
                new Line("LISTORD", '1', 100)));
        FixView refusedHere = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, bySession);
        assertThat(refusedHere.getString(REJECT_REASON)).as("Exchange Closed").isEqualTo("2");
        assertThat(refusedHere.getString(FixTags.TEXT)).startsWith("Line 3: ");
        assertThat(refusedHere.getAll(FixTags.SYMBOL)).containsExactly("LISTA", "LISTB", "LISTORD");
        assertThat(all(requester, "AG", bySession)).as("one answer").hasSize(1);
        assertNone(requester, "AI", bySession, 300);
        assertThat(List.of(refused, refusedHere)).allMatch(m -> "AG".equals(m.msgType()));
        assertEveryRfqMessageIsStandard();
    }
}
