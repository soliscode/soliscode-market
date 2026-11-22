/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.AuctionSubPhase;
import com.soliscode.market.api.TradingState;
import com.soliscode.market.app.config.TradingScheduler;
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0355 (RQ-21, Feature 011 Rule RF-LS, design "Lists") over the FIX wire, under the default
/// settings: each line invited as a single request is, with the list's id in RFQReqID (644)
/// (`PER_LINE`), and an invalid line refused alone (`INVALID_LINES`). Every message the clients send
/// is encoded with the standard FIX 4.4 dictionary.
///
/// Profile `topology-a-rfq-list`: ARTIOCLIENT1 requests; ARTIOCLIENT2 and ARTIOCLIENT3 deal LISTA to
/// LISTE; a line closes 2 s after the request and waits 2 s for an acceptance; at most 5 lines.
@Tag("system")
class RfqListSystemTest extends RfqListSupport {

    private static ArtioMarketDataTestClient marketData;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-list");
        logOnClients();
        marketData = PooledArtioClientSupport.startMdClient("localhost", mdPort, "ARTIOLISTMD", VENUE,
                aeronDirectory, venue);
    }

    @AfterAll
    static void stopTheVenue() {
        if (marketData != null) {
            marketData.stop();
        }
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
    }

    @Test
    @DisplayName("a list of several lines trades with two dealers line by line")
    void aListOfSeveralLinesTradesWithTwoDealersLineByLine() {
        marketData.requestTrades(true);
        marketData.subscribe("LISTA");
        marketData.subscribe("LISTB");
        String quoteReqId = id("LIST");
        requester.send(list(quoteReqId, new Line("LISTA", '1', 100), new Line("LISTB", '2', 200),
                new Line("LISTC", '1', 300)));

        // Each line taken on its own, the QuoteID its own RFQ id.
        String lineA = awaitLineTaken(quoteReqId, "LISTA").getString(FixTags.QUOTE_ID);
        String lineB = awaitLineTaken(quoteReqId, "LISTB").getString(FixTags.QUOTE_ID);
        String lineC = awaitLineTaken(quoteReqId, "LISTC").getString(FixTags.QUOTE_ID);
        assertThat(List.of(lineA, lineB, lineC)).allMatch(id -> id.startsWith("R")).doesNotHaveDuplicates();

        // PER_LINE: each dealer gets one QuoteRequest a line, its QuoteReqID the line's id, all
        // carrying the list's id in RFQReqID.
        FixView inviteA = awaitInvitation(dealer, "LISTA");
        FixView inviteB = awaitInvitation(dealer, "LISTB");
        FixView inviteC = awaitInvitation(otherDealer(), "LISTC");
        assertThat(inviteA.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(lineA);
        assertThat(inviteB.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(lineB);
        assertThat(inviteA.getString(146)).isEqualTo("1");
        String listId = inviteA.getString(RFQ_REQ_ID);
        assertThat(listId).startsWith("L");
        assertThat(inviteB.getString(RFQ_REQ_ID)).isEqualTo(listId);
        assertThat(inviteC.getString(RFQ_REQ_ID)).isEqualTo(listId);

        // ARTIOCLIENT2 is best on LISTA, ARTIOCLIENT3 on LISTB; each dealer quotes only some lines.
        String dealerA = id("DA");
        String otherA = id("OA");
        String dealerB = id("DB");
        String otherB = id("OB");
        dealer.send(lineQuote(lineA, "LISTA", dealerA, 9, 10, 100));
        otherDealer().send(lineQuote(lineA, "LISTA", otherA, 8, 12, 100));
        dealer.send(lineQuote(lineB, "LISTB", dealerB, 20, 25, 200));
        otherDealer().send(lineQuote(lineB, "LISTB", otherB, 21, 26, 200));
        String shownA = awaitShownFrom(quoteReqId, "LISTA", "10");
        String shownB = awaitShownFrom(quoteReqId, "LISTB", "21");

        // Lift ARTIOCLIENT2's offer on LISTA; hit ARTIOCLIENT3's bid on LISTB.
        String liftA = id("LIFTA");
        String hitB = id("HITB");
        requester.send(accept(liftA, shownA, "LISTA", '1', 100));
        requester.send(accept(hitB, shownB, "LISTB", '2', 200));
        FixView fillA = awaitWith(requester, "8", FixTags.CL_ORD_ID, liftA);
        FixView fillB = awaitWith(requester, "8", FixTags.CL_ORD_ID, hitB);
        assertThat(fillA.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(fillA.getString(FixTags.SYMBOL)).isEqualTo("LISTA");
        assertThat(fillA.getString(FixTags.LAST_PX)).isEqualTo("10");
        assertThat(fillB.getString(FixTags.SYMBOL)).isEqualTo("LISTB");
        assertThat(fillB.getString(FixTags.LAST_PX)).isEqualTo("21");
        assertThat(fillB.getString(FixTags.LAST_QTY)).isEqualTo("200");
        assertThat(awaitWith(dealer, "8", FixTags.CL_ORD_ID, dealerA).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(awaitWith(otherDealer(), "8", FixTags.CL_ORD_ID, otherB).getString(FixTags.EXEC_TYPE))
                .isEqualTo("F");

        // Losing dealers are told done away, line by line.
        assertThat(awaitWith(otherDealer(), "AJ", FixTags.QUOTE_ID, otherA).getString(694)).as("Done Away")
                .isEqualTo("5");
        assertThat(awaitWith(dealer, "AJ", FixTags.QUOTE_ID, dealerB).getString(694)).as("Done Away")
                .isEqualTo("5");

        // Each line's trade is on market data, marked as an RFQ trade.
        assertThat(awaitRfqPrint("LISTA")).isNotNull();
        assertThat(awaitRfqPrint("LISTB")).isNotNull();

        // LISTC had no quote: it expires on its own.
        FixView expired = awaitLine(requester, "AI", quoteReqId, "LISTC", "7");
        assertThat(expired.getString(FixTags.QUOTE_ID)).isEqualTo(lineC);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a dealer quotes a subset of the lines, passes one and the others end on their own")
    void aDealerQuotesASubsetOfTheLinesPassesOneAndTheOthersEndOnTheirOwn() {
        String quoteReqId = id("SUB");
        requester.send(list(quoteReqId, new Line("LISTA", '1', 100), new Line("LISTB", '1', 100),
                new Line("LISTC", '1', 100)));
        String lineA = awaitLineTaken(quoteReqId, "LISTA").getString(FixTags.QUOTE_ID);
        String lineB = awaitLineTaken(quoteReqId, "LISTB").getString(FixTags.QUOTE_ID);
        String lineC = awaitLineTaken(quoteReqId, "LISTC").getString(FixTags.QUOTE_ID);

        // ARTIOCLIENT2 quotes LISTA only and passes LISTB; ARTIOCLIENT3 passes everything.
        String quoteA = id("QA");
        dealer.send(lineQuote(lineA, "LISTA", quoteA, 9, 10, 100));
        dealer.send(linePass(lineB, "LISTB"));
        otherDealer().send(linePass(lineA, "LISTA"));
        otherDealer().send(linePass(lineB, "LISTB"));
        otherDealer().send(linePass(lineC, "LISTC"));
        String shownA = awaitShown(quoteReqId, "LISTA");

        // LISTB: every dealer passed, so it ends at once, "No quotes"; LISTC expires at the list's
        // window, unquoted by ARTIOCLIENT2.
        FixView endedB = awaitLine(requester, "AI", quoteReqId, "LISTB", "7");
        assertThat(endedB.getString(FixTags.QUOTE_ID)).isEqualTo(lineB);
        FixView endedC = awaitLine(requester, "AI", quoteReqId, "LISTC", "7");
        assertThat(endedC.getString(FixTags.QUOTE_ID)).isEqualTo(lineC);

        // LISTA still trades, after the other lines ended.
        String lift = id("LIFT");
        requester.send(accept(lift, shownA, "LISTA", '1', 100));
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, lift).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a line not accepted within the list's selection timeout expires on its own")
    void aLineNotAcceptedWithinTheListsSelectionTimeoutExpiresOnItsOwn() {
        String quoteReqId = id("SEL");
        requester.send(list(quoteReqId, new Line("LISTD", '1', 100), new Line("LISTE", '1', 100)));
        String lineD = awaitLineTaken(quoteReqId, "LISTD").getString(FixTags.QUOTE_ID);
        String lineE = awaitLineTaken(quoteReqId, "LISTE").getString(FixTags.QUOTE_ID);
        String quoteD = id("QD");
        String quoteE = id("QE");
        long sent = System.nanoTime();
        dealer.send(lineQuote(lineD, "LISTD", quoteD, 9, 10, 100));
        dealer.send(lineQuote(lineE, "LISTE", quoteE, 9, 10, 100));
        String shownD = awaitShown(quoteReqId, "LISTD");
        awaitShown(quoteReqId, "LISTE");

        // The requester takes LISTD at once and lets LISTE go: quoting closes at the list's 2 s window,
        // and LISTE expires 2 s later, its dealer told QuoteResponse 3 (Expired).
        String lift = id("LIFT");
        requester.send(accept(lift, shownD, "LISTD", '1', 100));
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, lift).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        FixView expired = awaitLine(requester, "AI", quoteReqId, "LISTE", "7");
        assertThat(expired.getString(FixTags.QUOTE_ID)).isEqualTo(lineE);
        assertThat(Duration.ofNanos(System.nanoTime() - sent)).as("the window, then the selection timeout")
                .isGreaterThanOrEqualTo(Duration.ofMillis(3_000));
        assertThat(awaitWith(dealer, "AJ", FixTags.QUOTE_ID, quoteE).getString(694)).as("Expired").isEqualTo("3");
    }

    @Test
    @DisplayName("an invalid line is refused alone and the others go on")
    void anInvalidLineIsRefusedAloneAndTheOthersGoOn() {
        String quoteReqId = id("BAD");
        requester.send(list(quoteReqId, new Line("LISTA", '1', 100), new Line("LISTORD", '1', 100),
                new Line("NOSUCH", '1', 100), new Line("LISTNODLR", '1', 100), new Line("LISTB", '1', 100)));

        // Refused by the session layer: an instrument that takes no RFQs, one the venue doesn't know;
        // by the engine: an instrument whose only dealer is logged off.
        FixView ord = awaitLine(requester, "AG", quoteReqId, "LISTORD", null);
        assertThat(ord.getString(REJECT_REASON)).as("Exchange Closed").isEqualTo("2");
        assertThat(ord.getString(146)).as("only the line").isEqualTo("1");
        assertThat(awaitLine(requester, "AG", quoteReqId, "NOSUCH", null).getString(REJECT_REASON))
                .as("Unknown Symbol").isEqualTo("1");
        FixView noDealer = awaitLine(requester, "AG", quoteReqId, "LISTNODLR", null);
        assertThat(noDealer.getString(REJECT_REASON)).as("No Market").isEqualTo("8");
        assertThat(noDealer.getString(FixTags.TEXT)).isEqualTo("No eligible dealers for this instrument");

        // The valid lines are taken and invited.
        String lineA = awaitLineTaken(quoteReqId, "LISTA").getString(FixTags.QUOTE_ID);
        awaitLineTaken(quoteReqId, "LISTB");
        assertThat(awaitInvitation(dealer, "LISTA").getString(FixTags.QUOTE_REQ_ID)).isEqualTo(lineA);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a list is refused as a whole for too many lines, an instrument on two lines, or its quotereqid")
    void aListIsRefusedAsAWholeForTooManyLinesAnInstrumentOnTwoLinesOrItsQuoteReqId() {
        String tooLong = id("LONG");
        requester.send(list(tooLong, new Line("LISTA", '1', 1), new Line("LISTB", '1', 1),
                new Line("LISTC", '1', 1), new Line("LISTD", '1', 1), new Line("LISTE", '1', 1),
                new Line("LISTNODLR", '1', 1)));
        FixView refused = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, tooLong);
        assertThat(refused.getString(REJECT_REASON)).as("Exceeds Limit").isEqualTo("3");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("List of 6 lines: the most is 5");
        assertThat(refused.getString(146)).as("every line named").isEqualTo("6");
        assertThat(refused.getAll(FixTags.SYMBOL)).containsExactly("LISTA", "LISTB", "LISTC", "LISTD", "LISTE",
                "LISTNODLR");

        String twice = id("TWICE");
        requester.send(list(twice, new Line("LISTA", '1', 1), new Line("LISTB", '1', 1), new Line("LISTA", '2', 1)));
        FixView dup = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, twice);
        assertThat(dup.getString(REJECT_REASON)).isEqualTo("99");
        assertThat(dup.getString(FixTags.TEXT)).isEqualTo("Instrument LISTA is on lines 1 and 3");

        // Refused as a whole, it reserved nothing: the same QuoteReqID opens a list.
        requester.send(list(twice, new Line("LISTA", '1', 1), new Line("LISTB", '1', 1)));
        awaitLineTaken(twice, "LISTA");
        awaitLineTaken(twice, "LISTB");
        // Taken, it is used.
        requester.clearCaptured();
        requester.send(list(twice, new Line("LISTC", '1', 1), new Line("LISTD", '1', 1)));
        FixView used = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, twice);
        assertThat(used.getString(FixTags.TEXT)).startsWith("Duplicate QuoteReqID");
        assertThat(used.getAll(FixTags.SYMBOL)).containsExactly("LISTC", "LISTD");
        assertNone(requester, "AI", twice, 300);
    }

    @Test
    @DisplayName("an acceptance naming the lists quotereqid needs a quoteid")
    void anAcceptanceNamingTheListsQuoteReqIdNeedsAQuoteId() {
        String quoteReqId = id("NOQID");
        requester.send(list(quoteReqId, new Line("LISTA", '1', 100), new Line("LISTB", '1', 100)));
        awaitLineTaken(quoteReqId, "LISTA");
        awaitLineTaken(quoteReqId, "LISTB");
        String respId = id("PASS");
        // FIX 4.4's QuoteResponse has no QuoteReqID; a client that sends one anyway (the venue's dictionary
        // keeps 131 on it, optional) is encoded with the venue's own.
        com.soliscode.market.session.artiogen.builder.QuoteResponseEncoder pass =
                new com.soliscode.market.session.artiogen.builder.QuoteResponseEncoder();
        pass.quoteRespID(respId);
        pass.quoteReqID(quoteReqId);
        pass.quoteRespType(6);
        pass.instrument().symbol("LISTA");
        requester.send(pass);
        FixView refused = awaitWith(requester, "j", 379, respId);
        assertThat(refused.getString(380)).as("Conditionally Required Field Missing").isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("QuoteID (117) is required for a list");
    }

    @Test
    @DisplayName("an open list ends at the close line by line")
    void anOpenListEndsAtTheCloseLineByLine() {
        String quoteReqId = id("CLOSE");
        requester.send(list(quoteReqId, new Line("LISTD", '1', 100), new Line("LISTE", '1', 100)));
        String lineD = awaitLineTaken(quoteReqId, "LISTD").getString(FixTags.QUOTE_ID);
        awaitLineTaken(quoteReqId, "LISTE");
        awaitInvitation(dealer, "LISTD");
        TradingScheduler scheduler = venue.getBean(TradingScheduler.class);
        scheduler.transition(64, TradingState.CLOSED, AuctionSubPhase.NONE);
        try {
            FixView ended = awaitLine(requester, "AI", quoteReqId, "LISTD", "6");
            assertThat(ended.getString(FixTags.QUOTE_ID)).isEqualTo(lineD);
            assertThat(ended.getString(FixTags.TEXT)).isEqualTo("Instrument closed");
            assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_REQ_ID, lineD).getString(QUOTE_STATUS)).isEqualTo("6");
            // The other line, on an instrument still trading, is not ended by LISTD's close.
            for (final FixView m : all(requester, "AI", quoteReqId)) {
                if ("LISTE".equals(m.getString(FixTags.SYMBOL))) {
                    assertThat(m.getString(QUOTE_STATUS)).isNotEqualTo("6");
                }
            }
        } finally {
            scheduler.transition(64, TradingState.CONTINUOUS, AuctionSubPhase.NONE);
        }
    }

    /// The venue's QuoteID of the quote shown on `symbol` at the price `px` (BidPx or OfferPx).
    private static String awaitShownFrom(final String quoteReqId, final String symbol, final String px) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && symbol.equals(m.getString(FixTags.SYMBOL))
                        && (m.isSetField(132) && px.equals(m.getString(132))
                            || m.isSetField(133) && px.equals(m.getString(133)))) {
                    return m.getString(FixTags.QUOTE_ID);
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no quote shown on " + symbol + " at " + px);
    }

    private static FixView awaitRfqPrint(final String symbol) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView snapshot : marketData.capturedSnapshots(symbol)) {
                if (snapshot.isSetField(275)) {
                    return snapshot;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + symbol + " print marked with MDMkt (275)");
    }
}
