/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.InstrumentService;
import com.soliscode.market.api.InstrumentUpdate;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqDealerFeedback;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0314 (RQ-14, Feature 011 design "What losing dealers learn", api-contracts "What losing dealers
/// learn") over the FIX wire: under each dealer-feedback level, what each losing dealer is told when
/// the RFQ trades. Three dealers quote 10, 11 and 12 on a buy and the requester takes 10: the dealer
/// at 11 is the cover, the dealer at 12 another loser. `NONE` tells each only that its quote was
/// removed (QuoteStatusReport 297=6); `TRADED_AWAY` QuoteResponse 694=5; `COVER` 694=4 to the cover and
/// 5 to the other; `BEST` the same with Price (44) the traded price. A dealer that never quoted is told
/// QuoteStatusReport 6 "Done away", or nothing under `NONE`. Then the requester taking the second best,
/// and a runtime change of an instrument's level.
///
/// Profile `topology-a-rfq-dealer-feedback`: Alpha (ARTIOCLIENT1) requests; Beta (ARTIOCLIENT2),
/// Epsilon (ARTIOCLIENT3) and Gamma (CODCLIENT1) deal. The venue's level is BEST, which FBBEST takes;
/// FBTA and FBNONE set their own, FBCOVER takes its group's; FBRUN's own is changed by the test.
@Tag("system")
class RfqDealerFeedbackSystemTest extends RfqListSupport {

    private static final int PRICE = 44;
    private static final int QUOTE_RESP_TYPE = 694;
    private static final int QUOTE_STATUS = 297;
    private static final String DONE_AWAY = "Done away";
    /// The instrument whose level the runtime test changes.
    private static final int FBRUN = 75;

    private static ArtioFixTestClient gamma;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-dealer-feedback");
        logOnClients();
        gamma = client("CODCLIENT1");
    }

    @AfterAll
    static void stopTheVenue() {
        if (gamma != null) {
            gamma.stop();
        }
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
        gamma.clearCaptured();
    }

    /// What a flow made: the RFQ's QuoteReqID and each dealer's own QuoteID.
    private record Flow(String quoteReqId, String beta, String epsilon, String gamma) { }

    /// Opens a buy on `symbol`; ARTIOCLIENT2 quotes 10, ARTIOCLIENT3 11 and, when `gammaQuotes`,
    /// CODCLIENT1 12; the requester takes the quote at `taken` and both fills arrive.
    private static Flow trade(final String symbol, final boolean gammaQuotes, final String taken) {
        String quoteReqId = id("FQ");
        String venueRfq = open(quoteReqId, symbol, null);
        venueRfq(otherDealer(), symbol);
        venueRfq(gamma, symbol);
        String beta = id("QB");
        String epsilon = id("QE");
        String gammaQuote = id("QG");
        dealer.send(quote(venueRfq, symbol, beta, "10", null));
        otherDealer().send(quote(venueRfq, symbol, epsilon, "11", null));
        awaitQuoteStatusOf(dealer, beta, "0");
        awaitQuoteStatusOf(otherDealer(), epsilon, "0");
        if (gammaQuotes) {
            gamma.send(quote(venueRfq, symbol, gammaQuote, "12", null));
            awaitQuoteStatusOf(gamma, gammaQuote, "0");
        }
        String shown = awaitShownAt(quoteReqId, taken);
        String respId = id("HIT");
        requester.send(accept(respId, shown, symbol, '1', 100));
        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        return new Flow(quoteReqId, beta, epsilon, gammaQuote);
    }

    /// The venue's QuoteID of the quote shown to the requester with OfferPx `offer`.
    private static String awaitShownAt(final String quoteReqId, final String offer) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && m.isSetField(133) && Double.parseDouble(m.getString(133)) == Double.parseDouble(offer)) {
                    return m.getString(FixTags.QUOTE_ID);
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no quote shown at " + offer + " on " + quoteReqId);
    }

    /// The QuoteResponse the dealer was told the outcome with, naming its own QuoteID.
    private static FixView notice(final ArtioFixTestClient c, final String ownQuoteId) {
        return awaitWith(c, "AJ", FixTags.QUOTE_ID, ownQuoteId);
    }

    private static void assertNotice(final ArtioFixTestClient c, final String ownQuoteId, final String respType,
                                     final String text, final double price) {
        FixView n = notice(c, ownQuoteId);
        assertThat(n.getString(QUOTE_RESP_TYPE)).as("QuoteRespType to %s", c.senderCompId()).isEqualTo(respType);
        assertThat(n.getString(FixTags.TEXT)).isEqualTo(text);
        if (price > 0) {
            assertThat(Double.parseDouble(n.getString(PRICE))).as("Price").isEqualTo(price);
        } else {
            assertThat(n.isSetField(PRICE)).as("no Price").isFalse();
        }
        assertThat(n.isSetField(132)).as("no BidPx").isFalse();
        assertThat(n.isSetField(133)).as("no OfferPx").isFalse();
        assertThat(n.isSetField(453)).as("no one named").isFalse();
    }

    /// No message to `c` about the RFQ it was invited to on `symbol` came before the invitation that
    /// follows it: the venue sends a dealer's messages in order, so the next invitation's arrival shows
    /// none is on its way.
    private static void assertToldNothingAbout(final ArtioFixTestClient c, final String firstRfq,
                                               final String symbol) {
        String quoteReqId = id("FN");
        requester.send(request(quoteReqId, symbol, null));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (venueRfq(c, symbol).equals(firstRfq)) {
            assertThat(System.nanoTime()).as("the next invitation reaches %s", c.senderCompId()).isLessThan(deadline);
            LockSupport.parkNanos(20_000_000L);
        }
        for (final FixView m : c.capturedMessages()) {
            if (("AI".equals(m.msgType()) || "AJ".equals(m.msgType())) && m.isSetField(FixTags.QUOTE_REQ_ID)) {
                assertThat(m.getString(FixTags.QUOTE_REQ_ID)).as("%s to %s", m.msgType(), c.senderCompId())
                        .isNotEqualTo(firstRfq);
            }
        }
        // The follow-up request ends when quoting closes (2 s): a requester shown no quote can't pass.
    }

    @Test
    @DisplayName("traded away tells every losing dealer it was done away")
    void tradedAwayTellsEveryLosingDealerItWasDoneAway() {
        Flow flow = trade("FBTA", true, "10");

        assertNotice(otherDealer(), flow.epsilon(), "5", DONE_AWAY, 0);
        assertNotice(gamma, flow.gamma(), "5", DONE_AWAY, 0);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("none tells each losing dealer only that its quote was removed")
    void noneTellsEachLosingDealerOnlyThatItsQuoteWasRemoved() {
        Flow flow = trade("FBNONE", true, "10");

        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {otherDealer(), gamma}) {
            String own = c == gamma ? flow.gamma() : flow.epsilon();
            FixView removed = awaitQuoteStatusOf(c, own, "6");
            assertThat(removed.isSetField(FixTags.TEXT)).isFalse();
            assertThat(c.capturedMessages().stream().filter(m -> "AJ".equals(m.msgType())
                    && own.equals(m.getString(FixTags.QUOTE_ID)))).as("no QuoteResponse to %s", c.senderCompId())
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("cover tells the second best it was the cover and the third done away")
    void coverTellsTheSecondBestItWasTheCoverAndTheThirdDoneAway() {
        Flow flow = trade("FBCOVER", true, "10");

        assertNotice(otherDealer(), flow.epsilon(), "4", "Cover", 0);
        assertNotice(gamma, flow.gamma(), "5", DONE_AWAY, 0);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("best tells the cover and the other loser with the traded price")
    void bestTellsTheCoverAndTheOtherLoserWithTheTradedPrice() {
        Flow flow = trade("FBBEST", true, "10");

        assertNotice(otherDealer(), flow.epsilon(), "4", "Cover", 10);
        assertNotice(gamma, flow.gamma(), "5", DONE_AWAY, 10);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("under cover the requester taking the second best makes the best the cover")
    void underCoverTheRequesterTakingTheSecondBestMakesTheBestTheCover() {
        Flow flow = trade("FBCOVER", true, "11");

        assertNotice(dealer, flow.beta(), "4", "Cover", 0);
        assertNotice(gamma, flow.gamma(), "5", DONE_AWAY, 0);
    }

    @Test
    @DisplayName("a dealer that never quoted is told done away by a quote status report")
    void aDealerThatNeverQuotedIsToldDoneAwayByAQuoteStatusReport() {
        trade("FBBEST", false, "10");
        String gammaRfq = venueRfq(gamma, "FBBEST");

        FixView ended = awaitWith(gamma, "AI", FixTags.QUOTE_REQ_ID, gammaRfq);
        assertThat(ended.getString(QUOTE_STATUS)).isEqualTo("6");
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo(DONE_AWAY);
        assertThat(ended.isSetField(PRICE)).isFalse();
    }

    @Test
    @DisplayName("under none a dealer that never quoted is told nothing")
    void underNoneADealerThatNeverQuotedIsToldNothing() {
        trade("FBNONE", false, "10");
        String gammaRfq = venueRfq(gamma, "FBNONE");

        assertToldNothingAbout(gamma, gammaRfq, "FBNONE");
    }

    @Test
    @DisplayName("a runtime change of an instruments level applies to the next rfq")
    void aRuntimeChangeOfAnInstrumentsLevelAppliesToTheNextRfq() throws Exception {
        InstrumentService instruments = venue.getBean(InstrumentService.class);
        Principal operator = new Principal("op", Set.of("VENUE_OPERATOR"), "T-0314");
        Flow before = trade("FBRUN", true, "10");
        assertNotice(otherDealer(), before.epsilon(), "5", DONE_AWAY, 0);

        instruments.updateInstrument(FBRUN, level(RfqDealerFeedback.COVER), operator, "T-0314").get();
        try {
            freshClients();
            gamma.clearCaptured();
            Flow after = trade("FBRUN", true, "10");
            assertNotice(otherDealer(), after.epsilon(), "4", "Cover", 0);
        } finally {
            instruments.updateInstrument(FBRUN, level(RfqDealerFeedback.TRADED_AWAY), operator, "T-0314").get();
        }
    }

    private static InstrumentUpdate level(final RfqDealerFeedback feedback) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(feedback));
    }
}
