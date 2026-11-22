/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.api.FieldOverride;
import com.soliscode.market.api.GroupUpdate;
import com.soliscode.market.api.InstrumentGroupService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.StandardFix44;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteStatusRequestEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0363 over the FIX wire: QuoteStatusRequest (35=a) answered for a session's own RFQs and quotes,
/// for each way FIX 4.4 asks, and after a reconnect. Every message the clients send here is encoded
/// with the standard FIX 4.4 dictionary (QuickFIX/J's `FIX44.xml`), and every QuoteStatusReport the
/// venue sends is checked against it.
///
/// ARTIOCLIENT1 requests; ARTIOCLIENT2 and ARTIOCLIENT3 are RFQW3's dealers. RFQW3's window is closed
/// by the requester (W-3), so it stays open for the 4 s safety bound of profile
/// `topology-a-rfq-lifecycle`, and then the requester has 2 s to accept.
@Tag("system")
class RfqQuoteStatusSystemTest extends RfqVenueSupport {

    private static final String SYMBOL = "RFQW3";
    /// How long after the expected answers no further one may arrive.
    private static final long SETTLE_NANOS = 300_000_000L;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-lifecycle");
        venue.getBean(InstrumentGroupService.class).updateGroup("RFQW3GRP", new GroupUpdate(
                null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(RfqWindowType.REQUESTER_CLOSE),
                FieldOverride.keep()), Principal.SYSTEM, "T-0363 W-3").get();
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
    @DisplayName("a status request is answered for each way fix 44 asks with the sessions own only")
    void aStatusRequestIsAnsweredForEachWayFix44AsksWithTheSessionsOwnOnly() {
        String quoteReqId = id("ALL");
        String venueRfq = openRfq(quoteReqId);
        String own = id("D");
        dealer.send(standardQuote(venueRfq, own));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        // Every instrument: Symbol [N/A], which the standard dictionary's required Instrument leaves.
        List<FixView> all = ask(requester, "[N/A]", "", '\0', 2);
        assertThat(all).anySatisfy(r -> {
            assertThat(r.getString(FixTags.QUOTE_ID)).as("the RFQ").isEqualTo(venueRfq);
            assertThat(r.getString(FixTags.QUOTE_REQ_ID)).as("the requester's own").isEqualTo(quoteReqId);
            assertThat(r.getString(297)).as("open").isEqualTo("0");
            assertThat(r.isSetField(126)).as("when quoting closes").isTrue();
        }).anySatisfy(r -> {
            assertThat(r.getString(FixTags.QUOTE_ID)).as("the quote shown").isEqualTo(shown);
            assertThat(r.getString(297)).isEqualTo("0");
        });
        // By request: its QuoteID is the RFQ's id, as on every report about the RFQ.
        assertThat(ask(requester, SYMBOL, venueRfq, '\0', 2)).extracting(r -> r.getString(FixTags.QUOTE_ID))
                .containsExactlyInAnyOrder(venueRfq, shown);
        // By quote.
        assertThat(ask(requester, "[N/A]", shown, '0', 1)).extracting(r -> r.getString(FixTags.QUOTE_ID))
                .containsExactly(shown);
        // By instrument: this one, and one with no RFQ of the session's.
        assertThat(ask(requester, SYMBOL, "", '1', 2)).extracting(r -> r.getString(FixTags.QUOTE_ID))
                .contains(venueRfq, shown);
        assertThat(ask(requester, "RFQPASS", "", '\0', 1)).singleElement()
                .satisfies(r -> assertThat(r.getString(297)).as("Quote Not Found").isEqualTo("9"));

        // The dealer: its invitation and its quote, by its own QuoteID.
        assertThat(ask(dealer, "[N/A]", "", '\0', 2)).anySatisfy(r -> {
            assertThat(r.getString(FixTags.QUOTE_ID)).isEqualTo(venueRfq);
            assertThat(r.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(venueRfq);
            assertThat(r.getString(297)).isEqualTo("0");
        }).anySatisfy(r -> {
            assertThat(r.getString(FixTags.QUOTE_ID)).isEqualTo(own);
            assertThat(r.getString(297)).isEqualTo("0");
        });
        // The other dealer, invited and not quoting: its invitation only.
        assertThat(ask(otherDealer(), SYMBOL, venueRfq, '\0', 1)).singleElement()
                .satisfies(r -> assertThat(r.getString(297)).isEqualTo("0"));

        // Nor the requester naming the dealer's QuoteID.
        assertThat(ask(requester, "[N/A]", own, '\0', 1)).singleElement()
                .satisfies(r -> assertThat(r.getString(297)).isEqualTo("9"));
        // SubscriptionRequestType 2: there is no subscription to end.
        assertThat(ask(requester, "[N/A]", "", '2', 1)).singleElement()
                .satisfies(r -> assertThat(r.getString(297)).as("Rejected").isEqualTo("5"));

        // Once the RFQ has ended (the requester passes), a dealer naming it is told nothing of it:
        // Quote Not Found, no QuoteReqID, no Symbol of the RFQ's.
        QuoteResponseEncoder pass = new QuoteResponseEncoder();
        pass.quoteRespID(id("PASS"));
        pass.quoteID(shown);
        pass.quoteRespType(6);
        pass.instrument().symbol(SYMBOL);
        requester.send(pass);
        requester.awaitQuoteStatus(quoteReqId, "4", TIMEOUT);
        assertThat(ask(dealer, "[N/A]", venueRfq, '\0', 1)).singleElement().satisfies(r -> {
            assertThat(r.getString(297)).isEqualTo("9");
            assertThat(r.getString(FixTags.QUOTE_ID)).as("the QuoteID named").isEqualTo(venueRfq);
            assertThat(r.getString(FixTags.SYMBOL)).isEqualTo("[N/A]");
            assertThat(r.isSetField(FixTags.QUOTE_REQ_ID)).isFalse();
        });

        assertEveryStatusReportIsStandard();
    }

    @Test
    @DisplayName("after a dealers reconnect the answer shows the quote its disconnect withdrew")
    void afterADealersReconnectTheAnswerShowsTheQuoteItsDisconnectWithdrew() {
        String quoteReqId = id("DLR");
        String venueRfq = openRfq(quoteReqId);
        venueRfq(otherDealer(), SYMBOL);
        String withdrawn = id("W");
        otherDealer().send(standardQuote(venueRfq, withdrawn));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        // rfq-cancel-on-disconnect is on (the default): the disconnect withdraws the quote.
        otherDealer().stop();
        otherDealer = null;
        awaitHeld("ARTIOCLIENT3");
        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, shown).getString(297)).isEqualTo("6");
        otherDealer = client("ARTIOCLIENT3");

        // Asked by the QuoteID it sent on its earlier logon (T-0353), and for everything.
        assertThat(ask(otherDealer(), SYMBOL, withdrawn, '\0', 1)).singleElement().satisfies(r -> {
            assertThat(r.getString(FixTags.QUOTE_ID)).as("its own QuoteID").isEqualTo(withdrawn);
            assertThat(r.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(venueRfq);
            assertThat(r.getString(297)).as("Removed from Market").isEqualTo("6");
            assertThat(r.getString(FixTags.TEXT)).isEqualTo("Quote withdrawn: the dealer disconnected");
        });
        assertThat(ask(otherDealer(), "[N/A]", "", '\0', 1)).anySatisfy(r -> {
            assertThat(r.getString(FixTags.QUOTE_ID)).isEqualTo(withdrawn);
            assertThat(r.getString(297)).isEqualTo("6");
        });
        assertEveryStatusReportIsStandard();
    }

    @Test
    @DisplayName("after a requesters reconnect the answer shows what is open and what the disconnect ended")
    void afterARequestersReconnectTheAnswerShowsWhatIsOpenAndWhatTheDisconnectEnded() {
        String ended = id("END");
        String endedRfq = openRfq(ended);

        requester.stop();
        awaitHeld("ARTIOCLIENT1");
        requester = client("ARTIOCLIENT1");
        String open = id("NEW");
        String openRfq = openRfq(open);

        assertThat(ask(requester, "[N/A]", endedRfq, '\0', 1)).singleElement().satisfies(r -> {
            assertThat(r.getString(FixTags.QUOTE_REQ_ID)).as("its own QuoteReqID, from its earlier logon")
                    .isEqualTo(ended);
            assertThat(r.getString(FixTags.QUOTE_ID)).isEqualTo(endedRfq);
            assertThat(r.getString(297)).as("Removed from Market").isEqualTo("6");
            assertThat(r.getString(FixTags.TEXT)).isEqualTo("Requester disconnected");
        });
        assertThat(ask(requester, "[N/A]", "", '\0', 2)).anySatisfy(r -> {
            assertThat(r.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(ended);
            assertThat(r.getString(297)).isEqualTo("6");
        }).anySatisfy(r -> {
            assertThat(r.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(open);
            assertThat(r.getString(FixTags.QUOTE_ID)).isEqualTo(openRfq);
            assertThat(r.getString(297)).as("open").isEqualTo("0");
        });
        assertEveryStatusReportIsStandard();
    }

    // --- helpers ---

    /// Opens an RFQ for 100 on RFQW3 in standard FIX 4.4 and returns its id, from the acknowledgement.
    private static String openRfq(final String quoteReqId) {
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder sym = request.relatedSymGroup(1);
        sym.instrument().symbol(SYMBOL);
        sym.side('1');
        sym.orderQtyData().orderQty(100L, 0);
        requester.send(request);
        String venueRfq = requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT).getString(FixTags.QUOTE_ID);
        assertThat(venueRfq).startsWith("R");
        return venueRfq;
    }

    private static QuoteEncoder standardQuote(final String venueRfq, final String quoteId) {
        QuoteEncoder quote = new QuoteEncoder();
        quote.quoteReqID(venueRfq);
        quote.quoteID(quoteId);
        quote.instrument().symbol(SYMBOL);
        quote.bidPx(1L, 0);
        quote.offerPx(12L, 0);
        quote.orderQtyData().orderQty(100L, 0);
        quote.quoteType(1);
        return quote;
    }

    /// Sends a QuoteStatusRequest in standard FIX 4.4 and returns its answers: the QuoteStatusReports
    /// echoing its QuoteStatusReqID, once at least `expected` have come and no more follow. A request
    /// for every instrument also finds the RFQs of this class's other tests; a narrowed one does not.
    private static List<FixView> ask(final ArtioFixTestClient c, final String symbol, final String quoteId,
                                     final char subscription, final int expected) {
        String statusReqId = id("SR");
        QuoteStatusRequestEncoder enc = new QuoteStatusRequestEncoder();
        enc.quoteStatusReqID(statusReqId);
        enc.instrument().symbol(symbol);
        if (!quoteId.isEmpty()) {
            enc.quoteID(quoteId);
        }
        if (subscription != '\0') {
            enc.subscriptionRequestType(subscription);
        }
        c.send(enc);
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<FixView> answers = answersTo(c, statusReqId);
        while (answers.size() < expected && System.nanoTime() < deadline) {
            LockSupport.parkNanos(20_000_000L);
            answers = answersTo(c, statusReqId);
        }
        LockSupport.parkNanos(SETTLE_NANOS);
        answers = answersTo(c, statusReqId);
        assertThat(answers).as("the answers to %s", statusReqId).hasSizeGreaterThanOrEqualTo(expected);
        return answers;
    }

    private static List<FixView> answersTo(final ArtioFixTestClient c, final String statusReqId) {
        List<FixView> answers = new ArrayList<>();
        for (final FixView m : c.capturedMessages()) {
            if ("AI".equals(m.msgType()) && m.isSetField(649) && statusReqId.equals(m.getString(649))) {
                answers.add(m);
            }
        }
        return answers;
    }

    private static void assertEveryStatusReportIsStandard() {
        List<String> found = new ArrayList<>();
        int checked = 0;
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {requester, dealer, otherDealer}) {
            if (c == null) {
                continue;
            }
            for (final FixView m : c.capturedMessages()) {
                if ("AI".equals(m.msgType())) {
                    checked++;
                    StandardFix44.dictionary().problems(m)
                            .forEach(p -> found.add(c.senderCompId() + " AI: " + p));
                }
            }
        }
        assertThat(checked).as("QuoteStatusReports checked").isPositive();
        assertThat(found).as("QuoteStatusReports outside the standard FIX 4.4 dictionary").isEmpty();
    }
}
