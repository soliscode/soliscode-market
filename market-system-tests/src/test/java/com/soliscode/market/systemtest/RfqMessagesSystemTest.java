/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.soliscode.market.test.TopologyASystemTest;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0302 (RQ-2) over the FIX wire (topology A): the RFQ messages a FIX 4.4 client can use, as
/// api-contracts "RFQ over FIX 4.4" (ADR 047) specifies.
///
/// ARTIOCLIENT1 requests 100 MSFT; ARTIOCLIENT2 and ARTIOCLIENT3 are its dealers.
/// - the dealers are invited with a QuoteRequest (35=R) they can price; the requester is
///   acknowledged (35=AI, 297=0);
/// - when quoting closes the requester is shown each quote (35=S) under the venue's QuoteID, and
///   hits by it;
/// - both fills are complete ExecutionReports marked OrdType D; the losing dealer is told it was
///   done away (35=AJ, 694=5, naming its own QuoteID; T-0351: no QuoteReqID, which FIX 4.4's
///   QuoteResponse does not have);
/// - a quote without the side the requester trades, a requester's QuoteRespType 5 and a request
///   for an instrument that takes no RFQs are refused, each with the message the contract names.
class RfqMessagesSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final long WINDOW_NANOS = Duration.ofMillis(2_500).toNanos();

    private ArtioFixTestClient dealer;
    private ArtioFixTestClient otherDealer;

    @BeforeEach
    void clients() {
        dealer = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        otherDealer = additionalArtioOrderEntryClient("ARTIOCLIENT3");
        for (final ArtioFixTestClient c : new ArtioFixTestClient[] {artioOrderEntryClient, dealer, otherDealer}) {
            c.clearCaptured();
        }
    }

    @Test
    @DisplayName("a dealer to client rfq end to end")
    void aDealerToClientRfqEndToEnd() {
        String quoteReqId = "QR-" + id();
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("MSFT")
                .side('1').orderQty(100).build());

        FixView ack = artioOrderEntryClient.awaitMessage("AI", TIMEOUT);
        assertThat(ack.getString(FixTags.QUOTE_REQ_ID)).as("the requester's own id").isEqualTo(quoteReqId);
        assertThat(ack.getString(297)).as("Accepted").isEqualTo("0");

        FixView invitation = dealer.awaitMessage("R", TIMEOUT);
        String venueRfq = invitation.getString(FixTags.QUOTE_REQ_ID);
        assertThat(venueRfq).startsWith("R");
        // T-0351: FIX 4.4 requires a QuoteID; a report about the whole RFQ carries the RFQ's id.
        assertThat(ack.getString(FixTags.QUOTE_ID)).isEqualTo(venueRfq);
        assertThat(invitation.getString(FixTags.SYMBOL)).isEqualTo("MSFT");
        assertThat(invitation.getString(54)).isEqualTo("1");
        assertThat(invitation.getString(38)).isEqualTo("100");
        assertThat(invitation.isSetField(126)).as("ExpireTime").isTrue();
        assertThat(invitation.getString(FixTags.TEXT)).isEqualTo("Invitation to quote");
        otherDealer.awaitMessage("R", TIMEOUT);
        long windowCloses = System.nanoTime() + WINDOW_NANOS;

        String winning = "W-" + id();
        String losing = "L-" + id();
        dealer.send(quote(venueRfq, winning, "10", "11"));
        assertThat(dealer.awaitMessage("AI", TIMEOUT).getString(297)).isEqualTo("0");
        otherDealer.send(quote(venueRfq, losing, "9", "12"));
        assertThat(otherDealer.awaitMessage("AI", TIMEOUT).getString(297)).isEqualTo("0");

        // Quoting closes: the requester is shown both quotes, each under the venue's QuoteID.
        LockSupport.parkNanos(Math.max(0L, windowCloses - System.nanoTime()));
        FixView shown = awaitQuoteWithOffer("11");
        String venueQuote = shown.getString(FixTags.QUOTE_ID);
        assertThat(venueQuote).startsWith("Q").isNotEqualTo(winning);
        assertThat(shown.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(quoteReqId);
        assertThat(shown.getString(132)).isEqualTo("10");
        assertThat(shown.getString(537)).as("Tradeable").isEqualTo("1");

        // The requester lifts it by the venue's QuoteID.
        String respId = "HIT-" + id();
        artioOrderEntryClient.clearCaptured();
        otherDealer.clearCaptured();
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(venueQuote).quoteRespType(1).build());

        FixView fill = artioOrderEntryClient.awaitMessage("8", TIMEOUT);
        assertThat(fill.getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(fill.getString(FixTags.CL_ORD_ID)).as("the hit's QuoteRespID").isEqualTo(respId);
        assertThat(fill.getString(693)).isEqualTo(respId);
        assertThat(fill.getString(40)).as("Previously Quoted").isEqualTo("D");
        assertThat(fill.getString(FixTags.SYMBOL)).isEqualTo("MSFT");
        assertThat(fill.getString(54)).isEqualTo("1");
        assertThat(fill.getString(38)).isEqualTo("100");
        assertThat(fill.getString(32)).isEqualTo("100");
        assertThat(fill.getString(FixTags.LAST_PX)).isEqualTo("11");
        assertThat(fill.isSetField(60)).as("TransactTime").isTrue();
        assertThat(fill.getString(75)).as("TradeDate").matches("\\d{8}");
        assertThat(fill.getString(37)).isEqualTo(venueRfq + "-1");

        FixView dealerFill = dealer.awaitMessage("8", TIMEOUT);
        assertThat(dealerFill.getString(FixTags.CL_ORD_ID)).as("the dealer's own QuoteID").isEqualTo(winning);
        assertThat(dealerFill.getString(54)).isEqualTo("2");

        FixView doneAway = otherDealer.awaitMessage("AJ", TIMEOUT);
        assertThat(doneAway.getString(694)).as("Done Away").isEqualTo("5");
        assertThat(doneAway.getString(FixTags.QUOTE_ID)).isEqualTo(losing);
        assertThat(doneAway.isSetField(FixTags.QUOTE_REQ_ID)).as("not in FIX 4.4's QuoteResponse").isFalse();
    }

    @Test
    @DisplayName("a quote without the side the requester trades is refused")
    void aQuoteWithoutTheSideTheRequesterTradesIsRefused() {
        String venueRfq = open("QR-" + id());

        dealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId("B-" + id()).symbol("MSFT")
                .bidPx("10").orderQty(100).quoteType(1).build());

        FixView refused = dealer.awaitMessage("AI", TIMEOUT);
        assertThat(refused.getString(297)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("OfferPx is required: the requester buys");
    }

    @Test
    @DisplayName("done away from the requester is refused not taken as a pass")
    void doneAwayFromTheRequesterIsRefusedNotTakenAsAPass() {
        String quoteReqId = "QR-" + id();
        open(quoteReqId);
        artioOrderEntryClient.clearCaptured();

        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create().quoteReqId(quoteReqId).quoteRespType(5)
                .build());

        assertThat(artioOrderEntryClient.awaitMessage("j", TIMEOUT).getString(380)).isEqualTo("0");
    }

    @Test
    @DisplayName("a request for an instrument that takes no rfqs is a quote request reject")
    void aRequestForAnInstrumentThatTakesNoRfqsIsAQuoteRequestReject() {
        String quoteReqId = "QR-" + id();
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("AAPL")
                .side('1').orderQty(100).build());

        FixView refused = artioOrderEntryClient.awaitMessage("AG", TIMEOUT);
        assertThat(refused.getString(FixTags.QUOTE_REQ_ID)).isEqualTo(quoteReqId);
        assertThat(refused.getString(658)).as("Exchange Closed").isEqualTo("2");
        assertThat(refused.getString(FixTags.TEXT)).contains("RFQ");
    }

    private String open(final String quoteReqId) {
        artioOrderEntryClient.send(ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("MSFT")
                .side('1').orderQty(100).build());
        String venueRfq = dealer.awaitMessage("R", TIMEOUT).getString(FixTags.QUOTE_REQ_ID);
        otherDealer.awaitMessage("R", TIMEOUT);
        dealer.clearCaptured();
        otherDealer.clearCaptured();
        return venueRfq;
    }

    private FixView awaitQuoteWithOffer(final String offer) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            for (final FixView m : artioOrderEntryClient.capturedMessages()) {
                if ("S".equals(m.msgType()) && offer.equals(m.getString(133))) {
                    return m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        throw new AssertionError("the requester was not shown the quote offering " + offer);
    }

    private static Encoder quote(final String venueRfq, final String quoteId,
            final String bid, final String offer) {
        return ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(quoteId).symbol("MSFT")
                .bidPx(bid).offerPx(offer).orderQty(100).quoteType(1).build();
    }

    private static String id() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}
