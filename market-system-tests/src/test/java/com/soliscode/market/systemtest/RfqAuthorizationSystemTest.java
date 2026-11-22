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
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import uk.co.real_logic.artio.builder.Encoder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0301 (RQ-1) over the FIX wire (topology A, ANONYMOUS anonymization): who may act on an RFQ.
///
/// ARTIOCLIENT1 requests on MSFT; ARTIOCLIENT2 and ARTIOCLIENT3 are its invited dealers;
/// ARTIOCLIENT2B is a dealer-only session (`rfq-role: DEALER`) that is not in MSFT's dealer list.
/// - a dealer-only session cannot request; an uninvited dealer cannot quote;
/// - a dealer cannot hit the requester's RFQ, nor withdraw another dealer's quote;
/// - a dealer's QuoteCancel withdraws its own quote and leaves the RFQ open, and the requester is
///   told, under its own QuoteReqID;
/// - the winning dealer receives its fill under ANONYMOUS (#292);
/// - a QuoteReqID cannot be used twice by a session; alphanumeric ids are echoed as sent.
class RfqAuthorizationSystemTest extends TopologyASystemTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int BUSINESS_REJECT_REASON = 380;
    private static final int QUOTE_STATUS = 297;
    /// The topology-a profile's quote window.
    private static final long WINDOW_NANOS = Duration.ofMillis(2_500).toNanos();

    private ArtioFixTestClient dealer;
    private ArtioFixTestClient otherDealer;
    private ArtioFixTestClient outsider;

    @BeforeEach
    void clients() {
        dealer = additionalArtioOrderEntryClient("ARTIOCLIENT2");
        otherDealer = additionalArtioOrderEntryClient("ARTIOCLIENT3");
        outsider = additionalArtioOrderEntryClient("ARTIOCLIENT2B");
        for (final ArtioFixTestClient c
                : new ArtioFixTestClient[] {artioOrderEntryClient, dealer, otherDealer, outsider}) {
            c.clearCaptured();
        }
    }

    @Test
    @DisplayName("a dealer only session cannot request quotes")
    void aDealerOnlySessionCannotRequestQuotes() {
        outsider.send(request("OUT-" + id()));

        // T-0302: a refused QuoteRequest is a QuoteRequestReject, 658=6 (Not Authorized to Request Quote).
        FixView refused = outsider.awaitMessage("AG", TIMEOUT);
        assertThat(refused.getString(658)).isEqualTo("6");
        assertThat(refused.getString(FixTags.TEXT)).contains("RFQ role is DEALER");
    }

    @Test
    @DisplayName("an uninvited dealer cannot quote")
    void anUninvitedDealerCannotQuote() {
        String venueRfq = open("QR-" + id());

        outsider.send(quote(venueRfq, "OUT-Q-" + id(), "10", "11"));

        assertThat(outsider.awaitMessage("AI", TIMEOUT).getString(QUOTE_STATUS)).as("Rejected").isEqualTo("5");
    }

    @Test
    @DisplayName("a dealer cannot hit the requesters rfq")
    void aDealerCannotHitTheRequestersRfq() {
        String quoteReqId = "QR-" + id();
        String venueRfq = open(quoteReqId);
        String dealerQuote = "D2-" + id();
        dealer.send(quote(venueRfq, dealerQuote, "10", "11"));
        dealer.awaitMessage("AI", TIMEOUT);
        dealer.clearCaptured();

        // T-0357: a dealer's QuoteResponse 1 on its own quote is its accept of a counter; with none
        // outstanding it is refused about its quote, and nothing trades.
        dealer.send(ArtioQuoteResponseBuilder.create().quoteReqId(venueRfq).quoteId(dealerQuote).quoteRespType(1)
                .build());
        FixView refused = dealer.awaitMessage("AI", TIMEOUT);
        assertThat(refused.getString(QUOTE_STATUS)).as("Rejected").isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("No counter outstanding on this quote");
        assertThat(artioOrderEntryClient.capturedMessages()).noneMatch(m -> "8".equals(m.msgType()));
        dealer.clearCaptured();
        dealer.send(ArtioQuoteResponseBuilder.create().quoteReqId(quoteReqId).quoteId(dealerQuote).quoteRespType(1)
                .build());
        assertThat(dealer.awaitMessage("j", TIMEOUT).getString(BUSINESS_REJECT_REASON))
                .as("the requester's own id is not the dealer's").isEqualTo("1");
    }

    @Test
    @DisplayName("a dealers quote cancel withdraws only its own quote and the winner gets its fill")
    void aDealersQuoteCancelWithdrawsOnlyItsOwnQuoteAndTheWinnerGetsItsFill() {
        String quoteReqId = "QR-" + id();
        String venueRfq = open(quoteReqId);
        String mine = "D2-" + id();
        String theirs = "D3-" + id();
        dealer.send(quote(venueRfq, mine, "10", "11"));
        assertThat(dealer.awaitMessage("AI", TIMEOUT).getString(FixTags.QUOTE_ID)).as("echoed as sent")
                .isEqualTo(mine);
        otherDealer.send(quote(venueRfq, theirs, "10", "12"));
        otherDealer.awaitMessage("AI", TIMEOUT);
        long windowCloses = System.nanoTime() + WINDOW_NANOS;
        // T-0303: under LIVE the requester is shown each quote as it arrives.
        String shown = artioOrderEntryClient.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        dealer.clearCaptured();
        artioOrderEntryClient.clearCaptured();

        // Naming another dealer's quote finds nothing of its own.
        dealer.send(ArtioQuoteCancelBuilder.create().quoteReqId(venueRfq).quoteId(theirs).quoteCancelType(1).build());
        assertThat(dealer.awaitMessage("AI", TIMEOUT).getString(QUOTE_STATUS)).as("Quote Not Found").isEqualTo("9");
        dealer.clearCaptured();

        // Cancel all: its own quote goes, the RFQ stays open.
        dealer.send(ArtioQuoteCancelBuilder.create().quoteReqId(venueRfq).quoteCancelType(4).build());
        assertThat(dealer.awaitMessage("AI", TIMEOUT).getString(QUOTE_STATUS)).as("Canceled All").isEqualTo("4");
        FixView told = artioOrderEntryClient.awaitMessage("AI", TIMEOUT);
        assertThat(told.getString(QUOTE_STATUS)).as("the requester: removed from market").isEqualTo("6");
        assertThat(told.getString(FixTags.QUOTE_REQ_ID)).as("the requester's own id").isEqualTo(quoteReqId);

        // After the window, the requester lifts the other dealer's quote; the winner is told.
        LockSupport.parkNanos(Math.max(0L, windowCloses - System.nanoTime()));
        otherDealer.clearCaptured();
        artioOrderEntryClient.send(ArtioQuoteResponseBuilder.create().quoteReqId(quoteReqId).quoteId(shown)
                .quoteRespType(1).build());
        assertThat(artioOrderEntryClient.awaitMessage("8", TIMEOUT).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        assertThat(otherDealer.awaitMessage("8", TIMEOUT).getString(FixTags.EXEC_TYPE))
                .as("the winning dealer's fill, under ANONYMOUS").isEqualTo("F");
    }

    @Test
    @DisplayName("a quote req id cannot be used twice by session")
    void aQuoteReqIdCannotBeUsedTwiceBySession() {
        String quoteReqId = "QR-dup_" + id();
        open(quoteReqId);
        artioOrderEntryClient.clearCaptured();

        artioOrderEntryClient.send(request(quoteReqId));

        FixView refused = artioOrderEntryClient.awaitMessage("AG", TIMEOUT);
        assertThat(refused.getString(658)).as("Other").isEqualTo("99");
        assertThat(refused.getString(FixTags.QUOTE_REQ_ID)).as("echoed as sent").isEqualTo(quoteReqId);
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Duplicate QuoteReqID: " + quoteReqId);
    }

    /// Opens an RFQ on MSFT and returns the venue's QuoteReqID, from the invitation to a dealer.
    private String open(final String quoteReqId) {
        artioOrderEntryClient.send(request(quoteReqId));
        String venueRfq = dealer.awaitMessage("R", TIMEOUT).getString(FixTags.QUOTE_REQ_ID);
        assertThat(venueRfq).as("the venue's RFQ id").startsWith("R").isNotEqualTo(quoteReqId);
        otherDealer.awaitMessage("R", TIMEOUT);
        dealer.clearCaptured();
        otherDealer.clearCaptured();
        return venueRfq;
    }

    private static Encoder request(final String quoteReqId) {
        return ArtioQuoteRequestBuilder.create().quoteReqId(quoteReqId).symbol("MSFT").side('1').orderQty(100)
                .build();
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
