/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.util.Set;
import java.util.concurrent.locks.LockSupport;

import org.jspecify.annotations.Nullable;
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
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0312 (RQ-12, Feature 011 design "Two-way requests and size disclosure", api-contracts "Acceptance")
/// over the FIX wire. A request without Side asks for a two-way market: dealers quote both sides and
/// the requester names its side when it accepts, by its hit or by a counter the dealer accepts; the
/// fills carry the side taken. An instrument, its group or the venue may hide the request's size from
/// dealers: the invitation then has no OrderQty, a dealer quotes without a size, and the trade is at the
/// requested size.
///
/// Profile `topology-a-rfq-two-way`: Alpha (ARTIOCLIENT1) requests; Beta (ARTIOCLIENT2) and Epsilon
/// (ARTIOCLIENT3) deal. The venue hides the size, which TWVENUE takes; TWSHOWN shows it by its own
/// setting, TWGROUP by its group's, TWOWN hides it in that group by its own; TWRUN's own is changed by
/// the test. Negotiation is on.
@Tag("system")
class RfqTwoWaySystemTest extends RfqListSupport {

    private static final int SIDE = 54;
    private static final int PRICE = 44;
    private static final int BID_PX = 132;
    private static final int OFFER_PX = 133;
    private static final int ORDER_QTY = 38;
    private static final int LAST_QTY = 32;
    private static final int BUSINESS_REJECT_REF_ID = 379;
    private static final int BUSINESS_REJECT_REASON = 380;
    private static final long QTY = 100;
    /// The instrument whose setting the runtime test changes.
    private static final int TWRUN = 95;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-two-way");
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

    // --- building messages ---

    /// A request on `symbol` for the quantity, without Side when `side` is `'\0'` (two-way).
    private static QuoteRequestEncoder rfq(final String quoteReqId, final String symbol, final char side) {
        QuoteRequestEncoder request = new QuoteRequestEncoder();
        request.quoteReqID(quoteReqId);
        QuoteRequestEncoder.RelatedSymGroupEncoder entry = request.relatedSymGroup(1);
        entry.instrument().symbol(symbol);
        if (side != '\0') {
            entry.side(side);
        }
        entry.orderQtyData().orderQty(QTY, 0);
        entry.quoteType(1);
        return request;
    }

    /// A tradeable two-sided Quote, with the size `size` stated in OrderQty, BidSize and OfferSize, or none.
    private static QuoteEncoder twoSided(final String venueRfq, final String symbol, final String quoteId,
                                         final long bid, final long offer, final @Nullable Long size) {
        QuoteEncoder quote = new QuoteEncoder();
        quote.quoteReqID(venueRfq);
        quote.quoteID(quoteId);
        quote.instrument().symbol(symbol);
        quote.bidPx(bid, 0);
        quote.offerPx(offer, 0);
        if (size != null) {
            quote.bidSize(size, 0);
            quote.offerSize(size, 0);
            quote.orderQtyData().orderQty(size, 0);
        }
        quote.quoteType(1);
        return quote;
    }

    /// The requester's hit of the venue's QuoteID, naming `side` (`'\0'` for none).
    private static QuoteResponseEncoder hit(final String respId, final String shown, final String symbol,
                                            final char side) {
        QuoteResponseEncoder hit = new QuoteResponseEncoder();
        hit.quoteRespID(respId);
        hit.quoteID(shown);
        hit.quoteRespType(1);
        hit.instrument().symbol(symbol);
        if (side != '\0') {
            hit.side(side);
        }
        return hit;
    }

    /// What a two-way flow made: the requester's QuoteReqID and each dealer's own QuoteID.
    private record Flow(String quoteReqId, String beta, String epsilon) { }

    /// Opens a two-way request on `symbol`: Beta quotes 9 / 12 and Epsilon 10 / 11, neither stating a size.
    private static Flow twoWayQuoted(final String symbol) {
        String quoteReqId = id("TW");
        requester.send(rfq(quoteReqId, symbol, '\0'));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String venueRfq = venueRfq(dealer, symbol);
        String otherRfq = venueRfq(otherDealer(), symbol);
        String beta = id("QB");
        String epsilon = id("QE");
        dealer.send(twoSided(venueRfq, symbol, beta, 9, 12, null));
        otherDealer().send(twoSided(otherRfq, symbol, epsilon, 10, 11, null));
        awaitQuoteStatusOf(dealer, beta, "0");
        awaitQuoteStatusOf(otherDealer(), epsilon, "0");
        return new Flow(quoteReqId, beta, epsilon);
    }

    /// The venue's QuoteID of the quote shown to the requester with `tag` (BidPx or OfferPx) at `price`.
    private static String awaitShownAt(final String quoteReqId, final int tag, final long price) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && m.isSetField(tag) && Double.parseDouble(m.getString(tag)) == price) {
                    return m.getString(FixTags.QUOTE_ID);
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no quote shown with " + tag + "=" + price + " on " + quoteReqId);
    }

    private static FixView fillTo(final ArtioFixTestClient c, final int tag, final String value) {
        FixView fill = awaitWith(c, "8", tag, value);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).as("a fill to %s", c.senderCompId()).isEqualTo("F");
        return fill;
    }

    private static double px(final FixView m, final int tag) {
        return Double.parseDouble(m.getString(tag));
    }

    private static FixView businessReject(final String refId) {
        return awaitWith(requester, "j", BUSINESS_REJECT_REF_ID, refId);
    }

    // --- two-way requests ---

    @Test
    @DisplayName("a two-way request is quoted on both sides and the requester buys at the best offer")
    void aTwoWayRequestIsQuotedOnBothSidesAndTheRequesterBuysAtTheBestOffer() {
        Flow flow = twoWayQuoted("TWSHOWN");
        FixView invitation = awaitInvitation(dealer, "TWSHOWN");
        assertThat(invitation.isSetField(SIDE)).as("no Side: a two-way request").isFalse();

        String respId = id("HIT");
        requester.send(hit(respId, awaitShownAt(flow.quoteReqId(), OFFER_PX, 11), "TWSHOWN", '1'));

        FixView mine = fillTo(requester, FixTags.CL_ORD_ID, respId);
        assertThat(mine.getString(SIDE)).as("the requester bought").isEqualTo("1");
        assertThat(px(mine, FixTags.LAST_PX)).as("at Epsilon's offer").isEqualTo(11.0);
        assertThat(px(mine, LAST_QTY)).isEqualTo((double) QTY);
        FixView theirs = fillTo(otherDealer(), FixTags.CL_ORD_ID, flow.epsilon());
        assertThat(theirs.getString(SIDE)).as("the dealer sold").isEqualTo("2");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a two-way request is sold at the best bid")
    void aTwoWayRequestIsSoldAtTheBestBid() {
        Flow flow = twoWayQuoted("TWSHOWN");

        String respId = id("HIT");
        requester.send(hit(respId, awaitShownAt(flow.quoteReqId(), BID_PX, 10), "TWSHOWN", '2'));

        FixView mine = fillTo(requester, FixTags.CL_ORD_ID, respId);
        assertThat(mine.getString(SIDE)).isEqualTo("2");
        assertThat(px(mine, FixTags.LAST_PX)).isEqualTo(10.0);
        assertThat(fillTo(otherDealer(), FixTags.CL_ORD_ID, flow.epsilon()).getString(SIDE)).isEqualTo("1");
    }

    @Test
    @DisplayName("a two-way hit without a side is refused and one naming its side then trades")
    void aTwoWayHitWithoutASideIsRefused() {
        Flow flow = twoWayQuoted("TWSHOWN");
        String shown = awaitShownAt(flow.quoteReqId(), OFFER_PX, 11);

        String noSide = id("HIT");
        requester.send(hit(noSide, shown, "TWSHOWN", '\0'));
        FixView reject = businessReject(noSide);
        assertThat(reject.getString(BUSINESS_REJECT_REASON)).isEqualTo("5");
        assertThat(reject.getString(FixTags.TEXT))
                .isEqualTo("Side (54) is required on a two-way request: 1 (Buy) or 2 (Sell)");

        String respId = id("HIT");
        requester.send(hit(respId, shown, "TWSHOWN", '1'));
        assertThat(fillTo(requester, FixTags.CL_ORD_ID, respId).getString(SIDE)).isEqualTo("1");
    }

    @Test
    @DisplayName("a hit naming the other side of a one-way request is refused")
    void aHitNamingTheOtherSideOfAOneWayRequestIsRefused() {
        String quoteReqId = id("OW");
        requester.send(rfq(quoteReqId, "TWSHOWN", '1'));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String beta = id("QB");
        dealer.send(twoSided(venueRfq(dealer, "TWSHOWN"), "TWSHOWN", beta, 9, 12, QTY));
        String shown = awaitShownAt(quoteReqId, OFFER_PX, 12);

        String wrong = id("HIT");
        requester.send(hit(wrong, shown, "TWSHOWN", '2'));
        FixView reject = businessReject(wrong);
        assertThat(reject.getString(BUSINESS_REJECT_REASON)).isEqualTo("0");
        assertThat(reject.getString(FixTags.TEXT)).isEqualTo("Side (54) must be 1 (Buy) on this request");

        String respId = id("HIT");
        requester.send(hit(respId, shown, "TWSHOWN", '\0'));
        assertThat(fillTo(requester, FixTags.CL_ORD_ID, respId).getString(SIDE)).isEqualTo("1");
    }

    @Test
    @DisplayName("a two-way counter names its side, reaches the dealer as one price, and trades that side")
    void aTwoWayCounterNamesItsSideAndTradesThatSide() {
        for (final char side : new char[] {'1', '2'}) {
            freshClients();
            Flow flow = twoWayQuoted("TWSHOWN");
            String shown = awaitShownAt(flow.quoteReqId(), BID_PX, 9);
            String counterId = id("CTR");
            QuoteResponseEncoder counter = new QuoteResponseEncoder();
            counter.quoteRespID(counterId);
            counter.quoteID(shown);
            counter.quoteRespType(2);
            counter.instrument().symbol("TWSHOWN");
            counter.side(side);
            counter.price(side == '1' ? 11 : 10, 0);
            requester.send(counter);

            FixView passedOn = awaitWith(dealer, "AJ", FixTags.QUOTE_ID, flow.beta());
            assertThat(passedOn.getString(694)).isEqualTo("2");
            assertThat(passedOn.getString(SIDE)).as("the side the requester trades").isEqualTo(String.valueOf(side));
            assertThat(px(passedOn, PRICE)).isEqualTo(side == '1' ? 11.0 : 10.0);
            assertThat(passedOn.isSetField(BID_PX) || passedOn.isSetField(OFFER_PX)).as("one price").isFalse();

            QuoteResponseEncoder accept = new QuoteResponseEncoder();
            accept.quoteRespID(id("ACC"));
            accept.quoteID(flow.beta());
            accept.quoteRespType(1);
            accept.instrument().symbol("TWSHOWN");
            dealer.send(accept);

            FixView fill = fillTo(requester, FixTags.CL_ORD_ID, counterId);
            assertThat(fill.getString(SIDE)).isEqualTo(String.valueOf(side));
            assertThat(px(fill, FixTags.LAST_PX)).isEqualTo(side == '1' ? 11.0 : 10.0);
        }
        assertEveryRfqMessageIsStandard();
    }

    // --- size disclosure ---

    /// The invitation to Beta on a buy request on `symbol`, after the request is acknowledged.
    private static FixView invitationOf(final String symbol) {
        String quoteReqId = id("SZ");
        requester.send(rfq(quoteReqId, symbol, '1'));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        venueRfq(dealer, symbol);
        return awaitInvitation(dealer, symbol);
    }

    @Test
    @DisplayName("the size is shown or hidden by the instrument, its group or the venue")
    void theSizeIsShownOrHiddenByTheInstrumentItsGroupOrTheVenue() {
        assertThat(invitationOf("TWSHOWN").getString(ORDER_QTY)).as("by its own setting").isEqualTo("100");
        assertThat(invitationOf("TWGROUP").getString(ORDER_QTY)).as("by its group").isEqualTo("100");
        assertThat(invitationOf("TWVENUE").isSetField(ORDER_QTY)).as("hidden by the venue").isFalse();
        assertThat(invitationOf("TWOWN").isSetField(ORDER_QTY)).as("hidden by its own setting in a showing group")
                .isFalse();
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("with the size hidden a dealer quotes without one, a stated size is refused, the trade is at the size")
    void withTheSizeHiddenADealerQuotesWithoutOneAndTheTradeIsAtTheRequestedSize() {
        String quoteReqId = id("HS");
        requester.send(rfq(quoteReqId, "TWVENUE", '1'));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        String venueRfq = venueRfq(dealer, "TWVENUE");
        assertThat(awaitInvitation(dealer, "TWVENUE").isSetField(ORDER_QTY)).isFalse();

        String stated = id("QB");
        dealer.send(twoSided(venueRfq, "TWVENUE", stated, 9, 12, QTY));
        FixView refused = awaitQuoteStatusOf(dealer, stated, "5");
        assertThat(refused.getString(FixTags.TEXT))
                .isEqualTo("The size is not shown on this RFQ: quote without BidSize, OfferSize or OrderQty");
        String sizeless = id("QB");
        dealer.send(twoSided(venueRfq, "TWVENUE", sizeless, 9, 12, null));
        awaitQuoteStatusOf(dealer, sizeless, "0");

        String respId = id("HIT");
        requester.send(hit(respId, awaitShownAt(quoteReqId, OFFER_PX, 12), "TWVENUE", '1'));
        assertThat(px(fillTo(requester, FixTags.CL_ORD_ID, respId), LAST_QTY)).isEqualTo((double) QTY);
        assertThat(px(fillTo(dealer, FixTags.CL_ORD_ID, sizeless), LAST_QTY)).as("told the size once it traded")
                .isEqualTo((double) QTY);
    }

    @Test
    @DisplayName("a runtime change of an instruments setting applies to the next rfq")
    void aRuntimeChangeOfAnInstrumentsSettingAppliesToTheNextRfq() throws Exception {
        InstrumentService instruments = venue.getBean(InstrumentService.class);
        Principal operator = new Principal("op", Set.of("VENUE_OPERATOR"), "T-0312");
        assertThat(invitationOf("TWRUN").isSetField(ORDER_QTY)).isTrue();

        instruments.updateInstrument(TWRUN, showSize(false), operator, "T-0312").get();
        try {
            freshClients();
            assertThat(invitationOf("TWRUN").isSetField(ORDER_QTY)).isFalse();
        } finally {
            instruments.updateInstrument(TWRUN, showSize(true), operator, "T-0312").get();
        }
    }

    private static InstrumentUpdate showSize(final boolean shown) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.set(shown));
    }
}
