/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteCancelEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0357 (RQ-18, Feature 011 design "Counters", api-contracts "8. Counter") over the FIX wire: a
/// requester counters a quote it was shown, and the countered dealer accepts (the trade at the counter's
/// price), re-quotes (a new quote the requester accepts) or declines (its quote stands), or lets the reply
/// window pass; the other dealers' quotes stay acceptable and they are told done away when the request
/// trades. A second counter to the same dealer, and a counter on a quote no longer live, are refused. A
/// two-way counter names its side and carries that side's price alone (T-0312); a line of a list is
/// countered as a single request is. Every message the clients send is encoded with the standard FIX 4.4
/// dictionary, and every RFQ message the venue sends them is checked against it.
///
/// Profile `topology-a-rfq-counter`: negotiation on, a 2 s reply window, quoting closing after 2 s;
/// Alpha (ARTIOCLIENT1) requests, Beta (ARTIOCLIENT2) and Epsilon (ARTIOCLIENT3) deal.
@Tag("system")
class RfqCounterSystemTest extends RfqListSupport {

    private static final int PRICE = 44;
    private static final int SIDE = 54;
    private static final int ORDER_QTY = 38;
    private static final int BID_PX = 132;
    private static final int OFFER_PX = 133;
    private static final int QUOTE_RESP_ID = 693;
    private static final int QUOTE_RESP_TYPE = 694;
    private static final int QUOTE_TYPE = 537;
    private static final long QTY = 100L;
    private static final String BUY = "CTBUY";
    private static final String TWO_WAY = "CTTWO";

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-counter");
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

    @AfterEach
    void everyRfqMessageWasStandard() {
        assertEveryRfqMessageIsStandard();
    }

    /// What a request made: its QuoteReqID, the venue's RFQ id the dealers know, each dealer's QuoteID and
    /// the venue's QuoteID of each as the requester was shown it.
    private record Rfq(String quoteReqId, String venueRfq, String beta, String epsilon, String betaShown,
                       String epsilonShown) { }

    /// A buy of 100 on CTBUY: Beta offers 10, Epsilon 11.
    private static Rfq buy() {
        String quoteReqId = id("CB");
        requester.send(list(quoteReqId, new Line(BUY, '1', QTY)));
        awaitLineTaken(quoteReqId, BUY);
        String venueRfq = awaitInvitation(dealer, BUY).getString(FixTags.QUOTE_REQ_ID);
        awaitInvitationNamed(otherDealer(), venueRfq);
        String beta = id("QB");
        String epsilon = id("QE");
        dealer.send(lineQuote(venueRfq, BUY, beta, 1, 10, QTY));
        otherDealer().send(lineQuote(venueRfq, BUY, epsilon, 1, 11, QTY));
        awaitQuoteStatusOf(dealer, beta, "0");
        awaitQuoteStatusOf(otherDealer(), epsilon, "0");
        return new Rfq(quoteReqId, venueRfq, beta, epsilon, awaitShownAt(quoteReqId, OFFER_PX, "10"),
                awaitShownAt(quoteReqId, OFFER_PX, "11"));
    }

    /// The invitation to `c` whose QuoteReqID is `venueRfq`.
    private static void awaitInvitationNamed(final ArtioFixTestClient c, final String venueRfq) {
        awaitWith(c, "R", FixTags.QUOTE_REQ_ID, venueRfq);
    }

    /// The venue's QuoteID of the quote shown to the requester on `quoteReqId` with `tag` (BidPx or
    /// OfferPx) at `price`.
    private static String awaitShownAt(final String quoteReqId, final int tag, final String price) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("S".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_REQ_ID)
                        && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && m.isSetField(tag) && Double.parseDouble(m.getString(tag)) == Double.parseDouble(price)) {
                    return m.getString(FixTags.QUOTE_ID);
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no quote shown at " + tag + "=" + price + " on " + quoteReqId);
    }

    /// The requester's counter on the venue QuoteID `shown`, its price in Price (44).
    private static QuoteResponseEncoder counter(final String respId, final String shown, final String symbol,
                                                final long price) {
        QuoteResponseEncoder c = new QuoteResponseEncoder();
        c.quoteRespID(respId);
        c.quoteID(shown);
        c.quoteRespType(2);
        c.instrument().symbol(symbol);
        c.price(price, 0);
        return c;
    }

    /// The dealer's answer to the counter on its own quote: 1 accepts, 6 declines.
    private static QuoteResponseEncoder answer(final String respId, final String ownQuote, final String symbol,
                                               final int quoteRespType, final @Nullable Long price) {
        QuoteResponseEncoder a = new QuoteResponseEncoder();
        a.quoteRespID(respId);
        a.quoteID(ownQuote);
        a.quoteRespType(quoteRespType);
        a.instrument().symbol(symbol);
        if (price != null) {
            a.price(price, 0);
        }
        return a;
    }

    /// The requester's pass, ending the RFQ, so that no test leaves one open.
    private static void pass(final String respId, final String shown, final String symbol) {
        QuoteResponseEncoder p = new QuoteResponseEncoder();
        p.quoteRespID(respId);
        p.quoteID(shown);
        p.quoteRespType(6);
        p.instrument().symbol(symbol);
        requester.send(p);
    }

    /// The counter passed on to `c`, naming its own QuoteID.
    private static FixView counterTo(final ArtioFixTestClient c, final String ownQuote) {
        return noticeTo(c, ownQuote, "2");
    }

    /// The QuoteResponse of `quoteRespType` to `c` naming its own QuoteID.
    private static FixView noticeTo(final ArtioFixTestClient c, final String ownQuote, final String quoteRespType) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if ("AJ".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID) && m.isSetField(QUOTE_RESP_TYPE)
                        && ownQuote.equals(m.getString(FixTags.QUOTE_ID))
                        && quoteRespType.equals(m.getString(QUOTE_RESP_TYPE))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no 694=" + quoteRespType + " to " + c.senderCompId() + " on " + ownQuote);
    }

    /// The QuoteStatusReport to `c` about the quote `quoteId` with `text`.
    private static FixView statusWithText(final ArtioFixTestClient c, final String quoteId, final String text) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : c.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_ID) && m.isSetField(FixTags.TEXT)
                        && quoteId.equals(m.getString(FixTags.QUOTE_ID)) && text.equals(m.getString(FixTags.TEXT))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no AI to " + c.senderCompId() + " on " + quoteId + ": " + text);
    }

    /// The QuoteStatusReport to the requester about its counter `counterId` (its QuoteRespID) with `text`.
    private static FixView reportOnCounter(final String counterId, final String text) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(QUOTE_RESP_ID) && m.isSetField(FixTags.TEXT)
                        && counterId.equals(m.getString(QUOTE_RESP_ID)) && text.equals(m.getString(FixTags.TEXT))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no report on counter " + counterId + ": " + text);
    }

    private static double px(final FixView m, final int tag) {
        return Double.parseDouble(m.getString(tag));
    }

    @Test
    @DisplayName("a counter accepted trades at its price and the other dealer is told done away")
    void aCounterAcceptedTradesAtItsPriceAndTheOtherDealerIsToldDoneAway() {
        Rfq rfq = buy();
        String counterId = id("CTR");

        requester.send(counter(counterId, rfq.betaShown(), BUY, 9));

        FixView passedOn = counterTo(dealer, rfq.beta());
        assertThat(px(passedOn, PRICE)).isEqualTo(9.0);
        assertThat(passedOn.getString(SIDE)).as("the requester buys").isEqualTo("1");
        assertThat(px(passedOn, ORDER_QTY)).isEqualTo(100.0);
        assertThat(passedOn.isSetField(BID_PX) || passedOn.isSetField(OFFER_PX)).as("one-way: Price only").isFalse();
        assertThat(passedOn.isSetField(FixTags.QUOTE_REQ_ID)).as("no QuoteReqID on a QuoteResponse").isFalse();

        String acceptId = id("ACC");
        dealer.send(answer(acceptId, rfq.beta(), BUY, 1, 9L));

        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, counterId);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(px(fill, FixTags.LAST_PX)).as("the counter's price").isEqualTo(9.0);
        assertThat(fill.getString(QUOTE_RESP_ID)).isEqualTo(counterId);
        FixView dealerFill = awaitWith(dealer, "8", QUOTE_RESP_ID, acceptId);
        assertThat(dealerFill.getString(FixTags.CL_ORD_ID)).as("its own QuoteID").isEqualTo(rfq.beta());
        assertThat(px(dealerFill, FixTags.LAST_PX)).isEqualTo(9.0);
        FixView doneAway = awaitWith(otherDealer(), "AJ", FixTags.QUOTE_ID, rfq.epsilon());
        assertThat(doneAway.getString(QUOTE_RESP_TYPE)).as("done away").isEqualTo("5");
        assertThat(otherDealer().capturedMessages()).as("the counter went to Beta only")
                .noneMatch(m -> "AJ".equals(m.msgType()) && "2".equals(m.getString(QUOTE_RESP_TYPE)));
    }

    @Test
    @DisplayName("a counter re-quoted is shown with the counter's QuoteRespID and the re-quote is accepted")
    void aCounterReQuotedIsShownWithTheCountersQuoteRespIdAndTheReQuoteIsAccepted() {
        Rfq rfq = buy();
        String counterId = id("CTR");
        requester.send(counter(counterId, rfq.betaShown(), BUY, 8));
        counterTo(dealer, rfq.beta());

        String requote = id("RQ");
        QuoteEncoder q = lineQuote(rfq.venueRfq(), BUY, requote, 1, 9, QTY);
        q.quoteType(3);
        q.quoteRespID(counterTo(dealer, rfq.beta()).getString(QUOTE_RESP_ID));
        dealer.send(q);

        FixView removed = awaitQuoteStatusOf(requester, rfq.betaShown(), "6");
        assertThat(removed.getString(FixTags.TEXT)).isEqualTo("Quote revised by the dealer");
        FixView shown = awaitWith(requester, "S", QUOTE_RESP_ID, counterId);
        assertThat(px(shown, OFFER_PX)).isEqualTo(9.0);
        assertThat(shown.getString(QUOTE_TYPE)).isEqualTo("3");
        String respId = id("HIT");
        requester.send(accept(respId, shown.getString(FixTags.QUOTE_ID), BUY, '1', QTY));
        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
        assertThat(px(fill, FixTags.LAST_PX)).isEqualTo(9.0);
    }

    @Test
    @DisplayName("a counter declined leaves the quote standing and the request open for another quote")
    void aCounterDeclinedLeavesTheQuoteStandingAndTheRequestOpenForAnotherQuote() {
        Rfq rfq = buy();
        String counterId = id("CTR");
        requester.send(counter(counterId, rfq.betaShown(), BUY, 9));
        counterTo(dealer, rfq.beta());

        dealer.send(answer(id("DEC"), rfq.beta(), BUY, 6, null));

        FixView declined = reportOnCounter(counterId, "Counter declined: the quote stands");
        assertThat(declined.getString(FixTags.QUOTE_ID)).as("the countered quote").isEqualTo(rfq.betaShown());
        assertThat(declined.getString(297)).isEqualTo("0");

        String again = id("CTR");
        requester.send(counter(again, rfq.betaShown(), BUY, 9));
        FixView refused = reportOnCounter(again, "A dealer is countered once per RFQ");
        assertThat(refused.getString(297)).isEqualTo("5");

        String respId = id("HIT");
        requester.send(accept(respId, rfq.epsilonShown(), BUY, '1', QTY));
        assertThat(px(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId), FixTags.LAST_PX)).isEqualTo(11.0);
        noticeTo(dealer, rfq.beta(), "5"); // the declining dealer is told done away
    }

    @Test
    @DisplayName("a counter left to the reply window ends and both sides are told the quote stands")
    void aCounterLeftToTheReplyWindowEndsAndBothSidesAreToldTheQuoteStands() {
        Rfq rfq = buy();
        String counterId = id("CTR");
        requester.send(counter(counterId, rfq.betaShown(), BUY, 9));
        counterTo(dealer, rfq.beta());

        FixView expired = reportOnCounter(counterId, "Counter expired: the quote stands");
        assertThat(expired.getString(297)).isEqualTo("0");
        FixView toDealer = statusWithText(dealer, rfq.beta(), "Counter expired: the quote stands");
        assertThat(toDealer.getString(297)).isEqualTo("0");

        String respId = id("HIT");
        requester.send(accept(respId, rfq.betaShown(), BUY, '1', QTY));
        assertThat(px(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId), FixTags.LAST_PX))
                .as("the quote at its own price").isEqualTo(10.0);
    }

    @Test
    @DisplayName("a counter on a quote no longer live is refused")
    void aCounterOnAQuoteNoLongerLiveIsRefused() {
        Rfq rfq = buy();
        QuoteCancelEncoder cancel = new QuoteCancelEncoder();
        cancel.quoteReqID(rfq.venueRfq());
        cancel.quoteID(rfq.beta());
        cancel.quoteCancelType(1);
        cancel.quoteEntriesGroup(1).instrument().symbol(BUY);
        dealer.send(cancel);
        awaitQuoteStatusOf(requester, rfq.betaShown(), "6");

        String counterId = id("CTR");
        requester.send(counter(counterId, rfq.betaShown(), BUY, 9));

        assertThat(reportOnCounter(counterId, "Quote no longer active").getString(297)).isEqualTo("5");
        pass(id("PASS"), rfq.epsilonShown(), BUY);
    }

    @Test
    @DisplayName("a two-way counter names its side and is passed on as that side's price alone")
    void aTwoWayCounterNamesItsSideAndIsPassedOnAsThatSidesPriceAlone() {
        String quoteReqId = id("C2");
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder entry = request.relatedSymGroup(1);
        entry.instrument().symbol(TWO_WAY);
        entry.orderQtyData().orderQty(QTY, 0);
        entry.quoteType(1);
        requester.send(request);
        awaitLineTaken(quoteReqId, TWO_WAY);
        String venueRfq = awaitInvitation(dealer, TWO_WAY).getString(FixTags.QUOTE_REQ_ID);
        String beta = id("QB");
        dealer.send(lineQuote(venueRfq, TWO_WAY, beta, 9, 12, QTY));
        String shown = awaitShownAt(quoteReqId, BID_PX, "9");

        String counterId = id("CTR");
        QuoteResponseEncoder c = new QuoteResponseEncoder();
        c.quoteRespID(counterId);
        c.quoteID(shown);
        c.quoteRespType(2);
        c.instrument().symbol(TWO_WAY);
        // T-0312 (RQ-12): the counter names the side it trades; the other side's price is not passed on.
        c.side('2');
        c.bidPx(10, 0);
        c.offerPx(11, 0);
        requester.send(c);

        FixView passedOn = counterTo(dealer, beta);
        assertThat(passedOn.isSetField(BID_PX)).as("one price").isFalse();
        assertThat(passedOn.isSetField(OFFER_PX)).isFalse();
        assertThat(px(passedOn, PRICE)).as("the price it trades at, its bid").isEqualTo(10.0);
        assertThat(passedOn.getString(SIDE)).as("the requester sells").isEqualTo("2");

        dealer.send(answer(id("ACC"), beta, TWO_WAY, 1, null));
        FixView fill = awaitWith(requester, "8", FixTags.CL_ORD_ID, counterId);
        assertThat(px(fill, FixTags.LAST_PX)).isEqualTo(10.0);
        assertThat(fill.getString(SIDE)).isEqualTo("2");
    }

    @Test
    @DisplayName("a line of a list is countered as a single request is")
    void aLineOfAListIsCounteredAsASingleRequestIs() {
        String quoteReqId = id("CL");
        requester.send(list(quoteReqId, new Line("CTLA", '1', QTY), new Line("CTLB", '1', QTY)));
        awaitLineTaken(quoteReqId, "CTLA");
        awaitLineTaken(quoteReqId, "CTLB");
        String lineA = awaitInvitation(dealer, "CTLA").getString(FixTags.QUOTE_REQ_ID);
        String lineB = awaitInvitation(dealer, "CTLB").getString(FixTags.QUOTE_REQ_ID);
        String quoteA = id("QA");
        String quoteB = id("QB");
        dealer.send(lineQuote(lineA, "CTLA", quoteA, 1, 10, QTY));
        dealer.send(lineQuote(lineB, "CTLB", quoteB, 1, 20, QTY));
        String shownA = awaitShown(quoteReqId, "CTLA");
        String shownB = awaitShown(quoteReqId, "CTLB");

        String counterId = id("CTR");
        requester.send(counter(counterId, shownA, "CTLA", 9));
        counterTo(dealer, quoteA);
        dealer.send(answer(id("ACC"), quoteA, "CTLA", 1, 9L));

        assertThat(px(awaitWith(requester, "8", FixTags.CL_ORD_ID, counterId), FixTags.LAST_PX)).isEqualTo(9.0);
        String respId = id("HIT");
        requester.send(accept(respId, shownB, "CTLB", '1', QTY));
        assertThat(px(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId), FixTags.LAST_PX))
                .as("the other line untouched").isEqualTo(20.0);
    }
}
