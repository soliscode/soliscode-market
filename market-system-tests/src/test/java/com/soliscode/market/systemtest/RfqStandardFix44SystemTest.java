/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.StandardFix44;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0351 over the FIX wire (topology A): RFQ in standard FIX 4.4. Every message the clients send
/// is encoded with the standard FIX 4.4 dictionary (codecs generated from QuickFIX/J's
/// `FIX44.xml`), and every RFQ message the venue sends them is checked against it.
///
/// ARTIOCLIENT1 requests 100 MSFT; ARTIOCLIENT2 quotes; ARTIOCLIENT3 is invited and never quotes.
/// - the requester accepts by the venue's QuoteID alone (FIX 4.4's QuoteResponse has no
///   QuoteReqID), and the RFQ trades;
/// - on a second RFQ the requester passes by the QuoteID of the quote it was shown, and the RFQ
///   ends;
/// - each request-level QuoteStatusReport carries a QuoteID, the RFQ's id; the dealer that quoted
///   is told by QuoteResponse naming its own QuoteID, without a QuoteReqID, and the dealer that
///   never quoted by QuoteStatusReport.
class RfqStandardFix44SystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long WINDOW_NANOS = Duration.ofMillis(2_500).toNanos();
    /// The RFQ messages the venue sends, all of which must be standard FIX 4.4.
    private static final Set<String> RFQ_MESSAGES = Set.of("R", "S", "AI", "AJ", "AG", "8", "j");

    private ArtioFixTestClient requester;
    private ArtioFixTestClient dealer;
    private ArtioFixTestClient silentDealer;

    @BeforeEach
    void clients() {
        requester = artioOrderEntryClient;
        dealer = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        silentDealer = additionalArtioOrderEntryClient("ARTIOCLIENT3");
        for (final ArtioFixTestClient c : List.of(requester, dealer, silentDealer)) {
            c.clearCaptured();
        }
    }

    @Test
    @DisplayName("an acceptance by quote id alone trades")
    void anAcceptanceByQuoteIdAloneTrades() {
        String quoteReqId = "QR-" + id();
        Rfq rfq = openAndQuote(quoteReqId, "D-" + id());

        String respId = "HIT-" + id();
        QuoteResponseEncoder hit = new QuoteResponseEncoder();
        hit.quoteRespID(respId);
        hit.quoteID(rfq.venueQuote());
        hit.quoteRespType(1);
        hit.instrument().symbol("MSFT");
        hit.side('1');
        hit.orderQtyData().orderQty(100L, 0);
        requester.send(hit);

        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).as("Trade").isEqualTo("F");
        assertThat(fill.getString(FixTags.CL_ORD_ID)).as("the acceptance's QuoteRespID").isEqualTo(respId);
        assertThat(fill.getString(FixTags.LAST_PX)).isEqualTo("11");
        awaitWith(dealer, "8", FixTags.CL_ORD_ID, rfq.dealerQuote());

        FixView told = awaitWith(silentDealer, "AI", FixTags.QUOTE_REQ_ID, rfq.venueRfq());
        assertThat(told.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(rfq.venueRfq());
        assertThat(told.getString(FixTags.QUOTE_ID)).as("the RFQ's id").isEqualTo(rfq.venueRfq());
        assertThat(told.getString(297)).as("Removed from Market").isEqualTo("6");
        assertThat(told.getString(FixTags.TEXT)).isEqualTo("Done away");

        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a pass by quote id alone ends the rfq")
    void aPassByQuoteIdAloneEndsTheRfq() {
        String quoteReqId = "QR-" + id();
        String dealerQuote = "D-" + id();
        Rfq rfq = openAndQuote(quoteReqId, dealerQuote);

        QuoteResponseEncoder pass = new QuoteResponseEncoder();
        pass.quoteRespID("PASS-" + id());
        pass.quoteID(rfq.venueQuote());
        pass.quoteRespType(6);
        pass.instrument().symbol("MSFT");
        requester.send(pass);

        FixView ended = requester.awaitQuoteStatus(quoteReqId, "4", TIMEOUT);
        assertThat(ended.getString(FixTags.QUOTE_ID)).as("the RFQ's id").isEqualTo(rfq.venueRfq());
        FixView dealerTold = awaitWith(dealer, "AJ", FixTags.QUOTE_ID, dealerQuote);
        assertThat(dealerTold.getString(694)).as("Pass").isEqualTo("6");
        assertThat(dealerTold.getString(FixTags.QUOTE_ID)).as("its own QuoteID").isEqualTo(dealerQuote);
        assertThat(dealerTold.isSetField(FixTags.QUOTE_REQ_ID)).as("not in FIX 4.4's QuoteResponse").isFalse();
        FixView silentTold = awaitWith(silentDealer, "AI", FixTags.QUOTE_REQ_ID, rfq.venueRfq());
        assertThat(silentTold.getString(297)).as("Canceled All").isEqualTo("4");
        assertThat(silentTold.getString(FixTags.QUOTE_ID)).isEqualTo(rfq.venueRfq());

        assertEveryRfqMessageIsStandard();
    }

    /// The venue's ids for an RFQ quoted on by `dealer`: its RFQ id, the dealer's QuoteID and the
    /// QuoteID the requester was shown.
    private record Rfq(String venueRfq, String dealerQuote, String venueQuote) { }

    private Rfq openAndQuote(final String quoteReqId, final String dealerQuote) {
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder sym = request.relatedSymGroup(1);
        sym.instrument().symbol("MSFT");
        sym.side('1');
        sym.orderQtyData().orderQty(100L, 0);
        requester.send(request);

        FixView ack = requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String venueRfq = dealer.awaitMessage("R", TIMEOUT).getString(FixTags.QUOTE_REQ_ID);
        assertThat(ack.getString(FixTags.QUOTE_ID)).as("the acknowledgement names the RFQ").isEqualTo(venueRfq);
        silentDealer.awaitMessage("R", TIMEOUT);
        long windowCloses = System.nanoTime() + WINDOW_NANOS;

        QuoteEncoder quote = new QuoteEncoder();
        quote.quoteReqID(venueRfq);
        quote.quoteID(dealerQuote);
        quote.instrument().symbol("MSFT");
        quote.bidPx(10L, 0);
        quote.offerPx(11L, 0);
        quote.orderQtyData().orderQty(100L, 0);
        quote.quoteType(1);
        dealer.send(quote);
        assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_ID, dealerQuote).getString(297)).isEqualTo("0");

        LockSupport.parkNanos(Math.max(0L, windowCloses - System.nanoTime()));
        String venueQuote = requester.awaitPresentedQuoteId(quoteReqId, null, TIMEOUT);
        assertThat(venueQuote).startsWith("Q");
        return new Rfq(venueRfq, dealerQuote, venueQuote);
    }

    private void assertEveryRfqMessageIsStandard() {
        List<String> found = new ArrayList<>();
        int checked = 0;
        for (final ArtioFixTestClient c : List.of(requester, dealer, silentDealer)) {
            for (final FixView m : c.capturedMessages()) {
                if (RFQ_MESSAGES.contains(m.msgType())) {
                    checked++;
                    StandardFix44.dictionary().problems(m).forEach(p -> found.add(c.senderCompId() + " "
                            + m.msgType() + ": " + p));
                }
            }
        }
        assertThat(checked).as("RFQ messages checked").isGreaterThanOrEqualTo(8);
        assertThat(found).as("RFQ messages outside the standard FIX 4.4 dictionary").isEmpty();
    }

    /// The first message of `type` whose `tag` is `value`. Each dealer session also hears of other
    /// tests' RFQs ending (a QuoteStatusReport to a dealer that never quoted), so a message type alone
    /// does not pick out this test's.
    private static FixView awaitWith(final ArtioFixTestClient c, final String type, final int tag,
                                     final String value) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if (type.equals(m.msgType()) && m.isSetField(tag) && value.equals(m.getString(tag))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + type + " with " + tag + "=" + value);
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
