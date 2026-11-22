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
import com.soliscode.market.test.PooledArtioClientSupport;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteRequestEncoder;
import com.soliscode.market.test.fix.standard.artiogen.builder.QuoteResponseEncoder;
import com.soliscode.market.test.marketdata.ArtioMarketDataTestClient;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0358 (Feature 011 design "Partial sizes", api-contracts "Quote", "5. Acceptance", "8. Counter") over
/// the FIX wire, every message in the standard FIX 4.4 dictionary. A dealer quotes less than the size
/// asked, down to the instrument's minimum, each side on its own size; the requester accepts at most the
/// size quoted, and the fills and the trade print on market data carry the size traded.
///
/// Profile `topology-a-rfq-partial-size`: Alpha (ARTIOCLIENT1) requests; Beta (ARTIOCLIENT2) and Epsilon
/// (ARTIOCLIENT3) deal; quantity-matching DEALER_QUANTITY. The minimum is the venue's 30 on PSVENUE, the
/// group's 50 on PSGROUP, PSOWN's own 40; PSRUN's own 40 is changed by the test.
@Tag("system")
class RfqPartialSizeSystemTest extends RfqListSupport {

    private static final int PRICE = 44;
    private static final int ORDER_QTY = 38;
    private static final int LAST_QTY = 32;
    private static final int CUM_QTY = 14;
    private static final int LEAVES_QTY = 151;
    private static final int BID_SIZE = 134;
    private static final int OFFER_SIZE = 135;
    private static final int OFFER_PX = 133;
    private static final int MD_ENTRY_SIZE = 271;
    private static final int MD_MKT = 275;
    private static final int BUSINESS_REJECT_REF_ID = 379;
    private static final int BUSINESS_REJECT_REASON = 380;
    private static final long QTY = 100;
    /// The instrument whose minimum the runtime test changes.
    private static final int PSRUN = 99;

    private static ArtioMarketDataTestClient marketData;

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-partial-size");
        logOnClients();
        marketData = PooledArtioClientSupport.startMdClient("localhost", mdPort, "ARTIOPARTMD", VENUE,
                aeronDirectory, venue);
        marketData.requestTrades(true);
        marketData.subscribe("PSOWN");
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

    // --- building messages ---

    /// A request on `symbol` for [#QTY], buying, or two-way when `side` is `'\0'`.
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

    /// A tradeable Quote at bid 9 and offer 11, each side's size as given (0 not sent).
    private static QuoteEncoder sized(final String venueRfq, final String symbol, final String quoteId,
                                      final long bidSize, final long offerSize) {
        QuoteEncoder quote = new QuoteEncoder();
        quote.quoteReqID(venueRfq);
        quote.quoteID(quoteId);
        quote.instrument().symbol(symbol);
        quote.bidPx(9, 0);
        quote.offerPx(11, 0);
        if (bidSize > 0) {
            quote.bidSize(bidSize, 0);
        }
        if (offerSize > 0) {
            quote.offerSize(offerSize, 0);
        }
        quote.quoteType(1);
        return quote;
    }

    /// The requester's hit of the venue's QuoteID for `qty` (0 sends no OrderQty), naming `side` ('\0' none).
    private static QuoteResponseEncoder hit(final String respId, final String shown, final String symbol,
                                            final char side, final long qty) {
        QuoteResponseEncoder hit = new QuoteResponseEncoder();
        hit.quoteRespID(respId);
        hit.quoteID(shown);
        hit.quoteRespType(1);
        hit.instrument().symbol(symbol);
        if (side != '\0') {
            hit.side(side);
        }
        if (qty != 0) {
            hit.orderQtyData().orderQty(qty, 0);
        }
        return hit;
    }

    /// Opens a buy (or, with `'\0'`, a two-way) request on `symbol`; returns its QuoteReqID and the venue's RFQ id
    /// as Beta knows it.
    private static String[] open(final String symbol, final char side) {
        String quoteReqId = id("PS");
        requester.send(rfq(quoteReqId, symbol, side));
        requester.awaitQuoteStatus(quoteReqId, "0", TIMEOUT);
        return new String[] {quoteReqId, venueRfq(dealer, symbol)};
    }

    /// The quote shown to the requester on `quoteReqId`.
    private static FixView awaitShownQuote(final String quoteReqId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && m.isSetField(OFFER_PX)) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no quote shown on " + quoteReqId);
    }

    private static FixView fillTo(final ArtioFixTestClient c, final String clOrdId) {
        FixView fill = awaitWith(c, "8", FixTags.CL_ORD_ID, clOrdId);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).as("a fill to %s", c.senderCompId()).isEqualTo("F");
        return fill;
    }

    private static double qty(final FixView m, final int tag) {
        return Double.parseDouble(m.getString(tag));
    }

    private static void assertFilled(final FixView fill, final long size) {
        assertThat(qty(fill, ORDER_QTY)).as("OrderQty").isEqualTo((double) size);
        assertThat(qty(fill, LAST_QTY)).as("LastQty").isEqualTo((double) size);
        assertThat(qty(fill, CUM_QTY)).as("CumQty").isEqualTo((double) size);
        assertThat(qty(fill, LEAVES_QTY)).as("LeavesQty").isZero();
    }

    /// The RFQ trade print (marked MDMkt) on `symbol` of `size`; other tests trade the symbol too.
    private static FixView awaitRfqPrint(final String symbol, final long size) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView snapshot : marketData.capturedSnapshots(symbol)) {
                if (snapshot.isSetField(MD_MKT) && snapshot.isSetField(MD_ENTRY_SIZE)
                        && qty(snapshot, MD_ENTRY_SIZE) == size) {
                    return snapshot;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("no " + symbol + " print of " + size + " marked with MDMkt (275)");
    }

    // --- the quote ---

    @Test
    @DisplayName("a quote for less than the size asked is taken and shown, and one below the minimum refused")
    void aQuoteForLessIsTakenAndShownAndOneBelowTheMinimumRefused() {
        String[] rfq = open("PSOWN", '1');
        String below = id("QB");
        dealer.send(sized(rfq[1], "PSOWN", below, 0, 39));
        assertThat(awaitQuoteStatusOf(dealer, below, "5").getString(FixTags.TEXT))
                .isEqualTo("Quoted OfferSize 39 is below the minimum, 40");

        String part = id("QB");
        dealer.send(sized(rfq[1], "PSOWN", part, 0, 60));
        awaitQuoteStatusOf(dealer, part, "0");
        FixView shown = awaitShownQuote(rfq[0]);
        assertThat(qty(shown, OFFER_SIZE)).as("shown at the dealer's size").isEqualTo(60.0);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("the minimum is the instrument's, its group's or the venue's")
    void theMinimumIsTheInstrumentsItsGroupsOrTheVenues() {
        for (final String[] c : new String[][] {{"PSOWN", "40"}, {"PSGROUP", "50"}, {"PSVENUE", "30"}}) {
            String symbol = c[0];
            long minimum = Long.parseLong(c[1]);
            String[] rfq = open(symbol, '1');
            String below = id("QB");
            dealer.send(sized(rfq[1], symbol, below, 0, minimum - 1));
            assertThat(awaitQuoteStatusOf(dealer, below, "5").getString(FixTags.TEXT)).as(symbol)
                    .isEqualTo("Quoted OfferSize " + (minimum - 1) + " is below the minimum, " + minimum);
            String at = id("QB");
            dealer.send(sized(rfq[1], symbol, at, 0, minimum));
            awaitQuoteStatusOf(dealer, at, "0");
        }
    }

    // --- the acceptance ---

    @Test
    @DisplayName("an acceptance for less than the quote trades that size, on both fills and the trade print")
    void anAcceptanceForLessTradesThatSizeOnTheFillsAndMarketData() {
        String[] rfq = open("PSOWN", '1');
        String beta = id("QB");
        dealer.send(sized(rfq[1], "PSOWN", beta, 0, 80));
        String shown = awaitShownQuote(rfq[0]).getString(FixTags.QUOTE_ID);

        String respId = id("HIT");
        requester.send(hit(respId, shown, "PSOWN", '\0', 50));
        assertFilled(fillTo(requester, respId), 50);
        assertFilled(fillTo(dealer, beta), 50);
        FixView print = awaitRfqPrint("PSOWN", 50);
        assertThat(print.getString(MD_MKT)).as("the size traded, on market data").isEqualTo("RFQ");
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("an acceptance for more than the quote is refused and the quote is accepted after")
    void anAcceptanceForMoreIsRefusedAndTheQuoteAcceptedAfter() {
        String[] rfq = open("PSOWN", '1');
        String beta = id("QB");
        dealer.send(sized(rfq[1], "PSOWN", beta, 0, 60));
        String shown = awaitShownQuote(rfq[0]).getString(FixTags.QUOTE_ID);

        String more = id("HIT");
        requester.send(hit(more, shown, "PSOWN", '\0', 70));
        FixView refused = awaitWith(requester, "8", FixTags.CL_ORD_ID, more);
        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("OrderQty (38) is above the quote's size, 60");

        String zero = id("HIT");
        requester.send(hit(zero, shown, "PSOWN", '\0', -1));
        FixView reject = awaitWith(requester, "j", BUSINESS_REJECT_REF_ID, zero);
        assertThat(reject.getString(BUSINESS_REJECT_REASON)).isEqualTo("0");
        assertThat(reject.getString(FixTags.TEXT)).isEqualTo("OrderQty (38) must be above 0");

        String whole = id("HIT");
        requester.send(hit(whole, shown, "PSOWN", '\0', 0));
        assertFilled(fillTo(requester, whole), 60);
        assertEveryRfqMessageIsStandard();
    }

    @Test
    @DisplayName("a two-way quote of unequal sides is shown and traded at each side's size")
    void aTwoWayQuoteOfUnequalSidesIsShownAndTradedAtEachSidesSize() {
        String[] rfq = open("PSOWN", '\0');
        String beta = id("QB");
        dealer.send(sized(rfq[1], "PSOWN", beta, 100, 55));
        FixView shown = awaitShownQuote(rfq[0]);
        assertThat(qty(shown, BID_SIZE)).isEqualTo(100.0);
        assertThat(qty(shown, OFFER_SIZE)).isEqualTo(55.0);

        String respId = id("HIT");
        requester.send(hit(respId, shown.getString(FixTags.QUOTE_ID), "PSOWN", '1', 0));
        assertFilled(fillTo(requester, respId), 55);
        assertEveryRfqMessageIsStandard();
    }

    // --- the counter ---

    @Test
    @DisplayName("a counter for part of the size reaches the dealer with its size and trades it")
    void aCounterForPartOfTheSizeTradesIt() {
        String[] rfq = open("PSOWN", '1');
        String beta = id("QB");
        dealer.send(sized(rfq[1], "PSOWN", beta, 0, 80));
        String shown = awaitShownQuote(rfq[0]).getString(FixTags.QUOTE_ID);

        String counterId = id("CTR");
        QuoteResponseEncoder counter = new QuoteResponseEncoder();
        counter.quoteRespID(counterId);
        counter.quoteID(shown);
        counter.quoteRespType(2);
        counter.instrument().symbol("PSOWN");
        counter.price(10, 0);
        counter.orderQtyData().orderQty(45, 0);
        requester.send(counter);

        FixView passedOn = awaitWith(dealer, "AJ", FixTags.QUOTE_ID, beta);
        assertThat(passedOn.getString(694)).isEqualTo("2");
        assertThat(qty(passedOn, ORDER_QTY)).as("the size the dealer is asked to trade").isEqualTo(45.0);
        assertThat(qty(passedOn, PRICE)).isEqualTo(10.0);

        QuoteResponseEncoder accept = new QuoteResponseEncoder();
        accept.quoteRespID(id("ACC"));
        accept.quoteID(beta);
        accept.quoteRespType(1);
        accept.instrument().symbol("PSOWN");
        dealer.send(accept);
        assertFilled(fillTo(requester, counterId), 45);
        assertEveryRfqMessageIsStandard();
    }

    // --- runtime ---

    @Test
    @DisplayName("a runtime change of an instrument's minimum applies to the next rfq")
    void aRuntimeChangeOfAnInstrumentsMinimumAppliesToTheNextRfq() throws Exception {
        InstrumentService instruments = venue.getBean(InstrumentService.class);
        Principal operator = new Principal("op", Set.of("VENUE_OPERATOR"), "T-0358");
        instruments.updateInstrument(PSRUN, minimum(70L), operator, "T-0358").get();
        try {
            String[] rfq = open("PSRUN", '1');
            String below = id("QB");
            dealer.send(sized(rfq[1], "PSRUN", below, 0, 60));
            assertThat(awaitQuoteStatusOf(dealer, below, "5").getString(FixTags.TEXT))
                    .isEqualTo("Quoted OfferSize 60 is below the minimum, 70");
        } finally {
            instruments.updateInstrument(PSRUN, minimum(40L), operator, "T-0358").get();
        }
    }

    private static InstrumentUpdate minimum(final long size) {
        return new InstrumentUpdate(null, null, null, null, null, null, null, null, null, null, null, null, null,
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(size));
    }
}
