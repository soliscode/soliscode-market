/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */
package com.soliscode.market.systemtest;

import java.time.Duration;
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
import com.soliscode.market.api.MembershipService;
import com.soliscode.market.api.Principal;
import com.soliscode.market.api.RfqRole;
import com.soliscode.market.api.RfqWindowType;
import com.soliscode.market.api.SessionUpdate;
import com.soliscode.market.session.artiogen.builder.QuoteStatusRequestEncoder;
import com.soliscode.market.test.fix.ArtioFixTestClient;
import com.soliscode.market.test.fix.FixTags;
import com.soliscode.market.test.fix.FixView;
import com.soliscode.market.test.fix.builder.ArtioNewOrderSingleBuilder;
import com.soliscode.market.test.fix.builder.ArtioOrderCancelRequestBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteCancelBuilder;
import com.soliscode.market.test.fix.builder.ArtioQuoteResponseBuilder;

import static org.assertj.core.api.Assertions.assertThat;

/// T-0305 (RQ-5): the Feature 011 acceptance criteria observable over FIX that no other system test
/// checked, each named in the test that checks it. On a venue of its own (profile
/// `topology-a-rfq-lifecycle`: quoting closes after 2 s, the requester has 2 s to accept). Where an
/// AC predates ADR 047, the test checks the behaviour api-contracts "RFQ over FIX 4.4" gives it.
@Tag("system")
class RfqAcceptanceSystemTest extends RfqVenueSupport {

    private static final long WINDOW_NANOS = Duration.ofMillis(2_300).toNanos();

    @BeforeAll
    static void startTheVenue() throws Exception {
        startVenue("topology-a", "topology-a-rfq-lifecycle");
        InstrumentGroupService groups = venue.getBean(InstrumentGroupService.class);
        groups.updateGroup("RFQW3GRP", window(RfqWindowType.REQUESTER_CLOSE), Principal.SYSTEM, "T-0305 W-3").get();
        groups.updateGroup("RFQW4GRP", window(RfqWindowType.FIRST_RESPONSE), Principal.SYSTEM, "T-0305 W-4").get();
        groups.updateGroup("RFQSEALW4GRP", window(RfqWindowType.FIRST_RESPONSE), Principal.SYSTEM, "T-0305").get();
        groups.updateGroup("RFQSEALW2GRP", new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.set(RfqWindowType.MIN_DEALER), FieldOverride.set(2)), Principal.SYSTEM, "T-0305").get();
        logOnClients();
    }

    private static GroupUpdate window(final RfqWindowType type) {
        return new GroupUpdate(null, FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(),
                FieldOverride.keep(), FieldOverride.keep(), FieldOverride.keep(), FieldOverride.set(type),
                FieldOverride.keep());
    }

    @AfterAll
    static void stopTheVenue() {
        stopVenue();
    }

    @BeforeEach
    void clearCaptured() {
        freshClients();
    }

    // --- quotes ---

    /// AC-RFQ-07, AC-RFQ-85, AC-RFQ-86: a quote once quoting has closed is refused (297=5, "Quote
    /// window has closed"; ADR 047: a QuoteStatusReport, not a QuoteRequestReject), and the RFQ,
    /// still presented, can be accepted.
    @Test
    @DisplayName("a quote after quoting has closed is refused")
    void aQuoteAfterQuotingHasClosedIsRefused() {
        String quoteReqId = id("LATE");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        long closes = System.nanoTime() + WINDOW_NANOS;
        dealer.send(quote(venueRfq, "RFQLIVE", id("A"), "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        LockSupport.parkNanos(Math.max(0L, closes - System.nanoTime()));

        String late = id("L");
        otherDealer().send(quote(venueRfq, "RFQLIVE", late, "11", null));

        FixView refused = awaitWith(otherDealer(), "AI", FixTags.QUOTE_ID, late);
        assertThat(refused.getString(297)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Quote window has closed");
        hitAndAwaitFill(quoteReqId, shown);
    }

    /// AC-RFQ-14: a first-response window (W-4) closes on the first quote.
    @Test
    @DisplayName("under W4 the first quote closes quoting")
    void underW4TheFirstQuoteClosesQuoting() {
        // T-0311 (Rule W-4): one dealer firm only, so the second quote comes from Firm Beta's other session.
        ArtioFixTestClient beta2 = client("ARTIOCLIENT2B");
        try {
            String quoteReqId = id("W4");
            String venueRfq = open(quoteReqId, "RFQW4", null);
            venueRfq(beta2, "RFQW4");
            String first = id("F");
            dealer.send(quote(venueRfq, "RFQW4", first, "12", null));
            assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_ID, first).getString(297)).isEqualTo("0");

            String second = id("S");
            beta2.send(quote(venueRfq, "RFQW4", second, "11", null));

            assertThat(awaitWith(beta2, "AI", FixTags.QUOTE_ID, second).getString(FixTags.TEXT))
                    .isEqualTo("Quote window has closed");
        } finally {
            beta2.stop();
        }
    }

    /// AC-RFQ-19: a dealer that has passed may not quote again.
    @Test
    @DisplayName("a dealer that passed may not quote")
    void aDealerThatPassedMayNotQuote() {
        String quoteReqId = id("PQ");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        dealer.send(pass(venueRfq, "RFQLIVE"));

        String after = id("P");
        dealer.send(quote(venueRfq, "RFQLIVE", after, "12", null));

        FixView refused = awaitWith(dealer, "AI", FixTags.QUOTE_ID, after);
        assertThat(refused.getString(297)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Dealer has passed; cannot resubmit");
    }

    /// AC-RFQ-27 (and AC-RFQ-26): under quote life END_AT_CLOSE (T-0361; RFQEND's) a ValidUntilTime later
    /// than the RFQ's close is refused; one before it is taken.
    @Test
    @DisplayName("a valid until time past the close is refused under END_AT_CLOSE")
    void aValidUntilTimePastTheCloseIsRefused() {
        String quoteReqId = id("VUT");
        String venueRfq = open(quoteReqId, "RFQEND", null);
        String tooLate = id("T");
        String inTime = id("I");

        dealer.send(quote(venueRfq, "RFQEND", tooLate, "12", utc(venueNow() + 60_000)));
        otherDealer().send(quote(venueRfq, "RFQEND", inTime, "12", utc(venueNow() + 1_000)));

        FixView refused = awaitWith(dealer, "AI", FixTags.QUOTE_ID, tooLate);
        assertThat(refused.getString(297)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("ValidUntilTime (62) is after the RFQ's ExpireTime");
        assertThat(awaitWith(otherDealer(), "AI", FixTags.QUOTE_ID, inTime).getString(297)).isEqualTo("0");
    }

    /// AC-RFQ-27 under the venue's default quote life, PAST_CLOSE (T-0361): the same quote is taken.
    @Test
    @DisplayName("a valid until time past the close is taken under PAST_CLOSE")
    void aValidUntilTimePastTheCloseIsTakenUnderPastClose() {
        String venueRfq = open(id("VUP"), "RFQLIVE", null);
        String late = id("L");

        dealer.send(quote(venueRfq, "RFQLIVE", late, "12", utc(venueNow() + 60_000)));

        assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_ID, late).getString(297)).isEqualTo("0");
    }

    /// AC-RFQ-29: when every tradeable quote has expired and no dealer is left, the RFQ ends at once.
    @Test
    @DisplayName("when the last quote expires and no dealer is left the rfq ends")
    void whenTheLastQuoteExpiresAndNoDealerIsLeftTheRfqEnds() {
        String quoteReqId = id("EXP");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        venueRfq(otherDealer(), "RFQLIVE");
        otherDealer().send(pass(venueRfq, "RFQLIVE"));
        dealer.send(quote(venueRfq, "RFQLIVE", id("E"), "12", utc(venueNow() + 400)));

        // First the quote's own expiry (297=7 with its QuoteID), then the RFQ's end (T-0351: the RFQ's
        // id as its QuoteID).
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        FixView ended = null;
        while (ended == null && System.nanoTime() < deadline) {
            for (final FixView m : requester.capturedMessages()) {
                if ("AI".equals(m.msgType()) && m.isSetField(FixTags.QUOTE_REQ_ID)
                        && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID))
                        && "7".equals(m.getString(297)) && m.isSetField(FixTags.QUOTE_ID)
                        && venueRfq.equals(m.getString(FixTags.QUOTE_ID))) {
                    ended = m;
                }
            }
            LockSupport.parkNanos(20_000_000L);
        }
        assertThat(ended).as("the RFQ's end").isNotNull();
        assertThat(ended.getString(FixTags.TEXT)).isEqualTo("No quotes");
    }

    /// AC-RFQ-74 (and AC-RFQ-75): under the EXACT quantity policy (the default) a quote for another
    /// quantity is refused.
    @Test
    @DisplayName("a quote for another quantity is refused")
    void aQuoteForAnotherQuantityIsRefused() {
        String quoteReqId = id("QTY");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String partial = id("Q");

        dealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(partial).symbol("RFQLIVE")
                .bidPx("1").offerPx("12").orderQty(50).quoteType(1).build());

        FixView refused = awaitWith(dealer, "AI", FixTags.QUOTE_ID, partial);
        assertThat(refused.getString(297)).isEqualTo("5");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Quoted quantity must match requested quantity");
    }

    /// AC-RFQ-04: a session whose RFQ role is REQUESTER may not quote (BusinessMessageReject 380=6).
    @Test
    @DisplayName("a requester only session may not quote")
    void aRequesterOnlySessionMayNotQuote() throws Exception {
        MembershipService membership = venue.getBean(MembershipService.class);
        membership.updateSession(VENUE, "CODCLIENT2", new SessionUpdate(null, null, RfqRole.REQUESTER, null),
                Principal.SYSTEM, "T-0305 requester only").get();
        ArtioFixTestClient buySide = client("CODCLIENT2");
        try {
            String venueRfq = open(id("RO"), "RFQLIVE", null);
            String own = id("R");

            buySide.send(quote(venueRfq, "RFQLIVE", own, "12", null));

            FixView refused = buySide.awaitMessage("j", TIMEOUT);
            assertThat(refused.getString(380)).as("Not Authorized").isEqualTo("6");
            assertThat(refused.getString(FixTags.TEXT)).contains("RFQ role is REQUESTER");
        } finally {
            buySide.stop();
            membership.updateSession(VENUE, "CODCLIENT2", new SessionUpdate(null, null, RfqRole.BOTH, null),
                    Principal.SYSTEM, "T-0305 restore").get();
        }
    }

    /// AC-RFQ-96: a request when none of the instrument's dealers is logged on is refused (658=8).
    @Test
    @DisplayName("a request no logged on dealer can answer is refused")
    void aRequestNoLoggedOnDealerCanAnswerIsRefused() {
        String quoteReqId = id("NOD");
        requester.send(request(quoteReqId, "RFQNODLR", null));

        FixView refused = awaitWith(requester, "AG", FixTags.QUOTE_REQ_ID, quoteReqId);
        assertThat(refused.getString(658)).as("No Market for Instrument").isEqualTo("8");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("No eligible dealers for this instrument");
    }

    // --- acceptance and the outcome ---

    /// AC-RFQ-49 and AC-RFQ-38: the requester may accept a quote that is not the best; the trade is at
    /// that quote's price, the winner gets only its fill, the other dealer is told it was done away.
    @Test
    @DisplayName("the requester accepts a non best quote and only the loser is told done away")
    void theRequesterAcceptsANonBestQuoteAndOnlyTheLoserIsToldDoneAway() {
        String quoteReqId = id("NB");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        venueRfq(otherDealer(), "RFQLIVE");
        String worse = id("W");
        dealer.send(quote(venueRfq, "RFQLIVE", worse, "12", null));
        String better = id("B");
        otherDealer().send(quote(venueRfq, "RFQLIVE", better, "11", null));
        String shownWorse = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT);

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shownWorse).quoteRespType(1).build());

        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId).getString(FixTags.LAST_PX)).isEqualTo("12");
        assertThat(awaitWith(dealer, "8", FixTags.CL_ORD_ID, worse).getString(FixTags.EXEC_TYPE)).isEqualTo("F");
        // T-0351: a QuoteResponse names the dealer's quote by its own QuoteID (FIX 4.4 has no 131 on it).
        assertThat(awaitWith(otherDealer(), "AJ", FixTags.QUOTE_ID, better).getString(694))
                .as("Done Away").isEqualTo("5");
        LockSupport.parkNanos(Duration.ofMillis(300).toNanos());
        assertThat(dealer.capturedMessages()).as("the winner is not told it was done away")
                .noneMatch(m -> "AJ".equals(m.msgType()) && worse.equals(m.getString(FixTags.QUOTE_ID)));
    }

    /// AC-RFQ-34: an acceptance of a quote its dealer has withdrawn is refused with an
    /// ExecutionReport reject.
    @Test
    @DisplayName("an acceptance of a withdrawn quote is refused")
    void anAcceptanceOfAWithdrawnQuoteIsRefused() {
        String quoteReqId = id("WDH");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        String own = id("Q");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        dealer.send(ArtioQuoteCancelBuilder.create().quoteReqId(venueRfq).quoteId(own).quoteCancelType(1).build());
        awaitWith(requester, "AI", FixTags.QUOTE_ID, shown);

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());

        FixView refused = awaitWith(requester, "8", FixTags.CL_ORD_ID, respId);
        assertThat(refused.getString(FixTags.EXEC_TYPE)).isEqualTo("8");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Quote no longer active");
    }

    /// AC-RFQ-39 and AC-RFQ-13b: the requester's pass ends the RFQ; the requester is told 297=4, the
    /// dealer that quoted QuoteResponse 6 and the one that did not QuoteStatusReport 297=4 (T-0351).
    @Test
    @DisplayName("the requesters pass ends the rfq and every dealer is told")
    void theRequestersPassEndsTheRfqAndEveryDealerIsTold() {
        String quoteReqId = id("RP");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        venueRfq(otherDealer(), "RFQLIVE");
        String own = id("Q");
        dealer.send(quote(venueRfq, "RFQLIVE", own, "12", null));
        requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(id("PASS")).quoteReqId(quoteReqId)
                .quoteRespType(6).build());

        assertThat(requester.awaitQuoteStatus(quoteReqId, "4", TIMEOUT).getString(FixTags.TEXT))
                .isEqualTo("The requester passed");
        assertThat(awaitWith(dealer, "AJ", FixTags.QUOTE_ID, own).getString(694)).as("Pass").isEqualTo("6");
        assertThat(awaitWith(otherDealer(), "AI", FixTags.QUOTE_REQ_ID, venueRfq).getString(297))
                .as("Canceled All").isEqualTo("4");
    }

    /// AC-RFQ-13a: under W-3 the requester's pass ends the RFQ; it does not close the window into a
    /// presentation.
    @Test
    @DisplayName("under W3 the requesters pass ends the rfq")
    void underW3TheRequestersPassEndsTheRfq() {
        String quoteReqId = id("W3P");
        String venueRfq = open(quoteReqId, "RFQW3", null);
        venueRfq(otherDealer(), "RFQW3");
        String own = id("Q");
        dealer.send(quote(venueRfq, "RFQW3", own, "12", null));
        requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(id("PASS")).quoteReqId(quoteReqId)
                .quoteRespType(6).build());

        requester.awaitQuoteStatus(quoteReqId, "4", TIMEOUT);
        assertThat(awaitWith(dealer, "AJ", FixTags.QUOTE_ID, own).getString(694)).as("Pass").isEqualTo("6");
        assertThat(awaitWith(otherDealer(), "AI", FixTags.QUOTE_REQ_ID, venueRfq).getString(297))
                .as("Canceled All").isEqualTo("4");
    }

    /// AC-RFQ-13: under W-3 quoting stays open past the 2 s timer, but closes at `max-timer-seconds`
    /// (4 s here); the RFQ, presented, can then be accepted.
    @Test
    @DisplayName("under W3 quoting closes at max timer seconds")
    void underW3QuotingClosesAtMaxTimerSeconds() {
        String quoteReqId = id("W3C");
        String venueRfq = open(quoteReqId, "RFQW3", null);
        long cap = System.nanoTime() + Duration.ofMillis(4_300).toNanos();
        venueRfq(otherDealer(), "RFQW3");
        dealer.send(quote(venueRfq, "RFQW3", id("Q"), "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        LockSupport.parkNanos(Math.max(0L, cap - System.nanoTime()));

        String late = id("L");
        otherDealer().send(quote(venueRfq, "RFQW3", late, "11", null));
        assertThat(awaitWith(otherDealer(), "AI", FixTags.QUOTE_ID, late).getString(FixTags.TEXT))
                .isEqualTo("Quote window has closed");
        hitAndAwaitFill(quoteReqId, shown);
    }

    /// AC-RFQ-41 (ADR 047): a requester's QuoteCancel once quotes are presented is refused
    /// (BusinessMessageReject 380=6), and the RFQ goes on.
    @Test
    @DisplayName("a requesters quote cancel once quotes are presented is refused")
    void aRequestersQuoteCancelOnceQuotesArePresentedIsRefused() {
        String quoteReqId = id("RQC");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        long closes = System.nanoTime() + WINDOW_NANOS;
        dealer.send(quote(venueRfq, "RFQLIVE", id("Q"), "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        LockSupport.parkNanos(Math.max(0L, closes - System.nanoTime()));

        requester.send(ArtioQuoteCancelBuilder.create().quoteReqId(quoteReqId).build());

        FixView refused = awaitWith(requester, "j", 372, "Z");
        assertThat(refused.getString(380)).as("Not Authorized").isEqualTo("6");
        hitAndAwaitFill(quoteReqId, shown);
    }

    /// AC-RFQ-82: under SEALED and a min-dealer window (W-2, two dealers) nothing is shown until the
    /// second quote closes quoting; then both are, and either can be accepted.
    @Test
    @DisplayName("under sealed and W2 quotes are shown when the minimum have quoted")
    void underSealedAndW2QuotesAreShownWhenTheMinimumHaveQuoted() {
        String quoteReqId = id("SW2");
        String venueRfq = open(quoteReqId, "RFQSEALW2", null);
        venueRfq(otherDealer(), "RFQSEALW2");
        String first = id("A");
        dealer.send(quote(venueRfq, "RFQSEALW2", first, "12", null));
        awaitWith(dealer, "AI", FixTags.QUOTE_ID, first);
        LockSupport.parkNanos(Duration.ofMillis(500).toNanos());
        assertThat(requester.capturedMessages()).as("nothing shown before quoting closes")
                .noneMatch(m -> "S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID)));

        String second = id("B");
        otherDealer().send(quote(venueRfq, "RFQSEALW2", second, "11", null));
        awaitWith(otherDealer(), "AI", FixTags.QUOTE_ID, second);
        // The second quote closed quoting (W-2), well before the 2 s timer: a revision is refused.
        String revision = id("R");
        dealer.send(quote(venueRfq, "RFQSEALW2", revision, "10", null));
        assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_ID, revision).getString(FixTags.TEXT))
                .isEqualTo("Quote window has closed");
        requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        hitAndAwaitFill(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT));
    }

    /// AC-RFQ-83: under SEALED and a first-response window (W-4) nothing is shown before the first
    /// quote, which closes quoting and is shown; a second quote is refused.
    @Test
    @DisplayName("under sealed and W4 the first quote is shown as it closes quoting")
    void underSealedAndW4TheFirstQuoteIsShownAsItClosesQuoting() {
        // T-0311 (Rule W-4): one dealer firm only, so the second quote comes from Firm Beta's other session.
        ArtioFixTestClient beta2 = client("ARTIOCLIENT2B");
        try {
            String quoteReqId = id("SW4");
            String venueRfq = open(quoteReqId, "RFQSEALW4", null);
            venueRfq(beta2, "RFQSEALW4");
            assertThat(requester.capturedMessages()).as("nothing shown before a quote")
                    .noneMatch(m -> "S".equals(m.msgType()) && quoteReqId.equals(m.getString(FixTags.QUOTE_REQ_ID)));

            String first = id("A");
            dealer.send(quote(venueRfq, "RFQSEALW4", first, "12", null));
            awaitWith(dealer, "AI", FixTags.QUOTE_ID, first);
            // At once, well before the 2 s timer: the first quote closed quoting (W-4).
            String second = id("B");
            beta2.send(quote(venueRfq, "RFQSEALW4", second, "11", null));
            assertThat(awaitWith(beta2, "AI", FixTags.QUOTE_ID, second).getString(FixTags.TEXT))
                    .isEqualTo("Quote window has closed");
            hitAndAwaitFill(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT));
        } finally {
            beta2.stop();
        }
    }

    /// AC-RFQ-67 (#298): a dealer invited and logged off before quoting is still owed the RFQ's end;
    /// that notice is not kept for it, so the session it logs on with next is not told of the old RFQ.
    @Test
    @DisplayName("a dealer back soon after leaving is not told of an rfq that ended while it was away")
    void aDealerBackSoonAfterLeavingIsNotToldOfAnRfqThatEndedWhileItWasAway() {
        String quoteReqId = id("AWAY");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        venueRfq(otherDealer(), "RFQLIVE");
        otherDealer().stop();
        otherDealer = null;

        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(id("PASS")).quoteReqId(quoteReqId)
                .quoteRespType(6).build());
        requester.awaitQuoteStatus(quoteReqId, "4", TIMEOUT);
        assertThat(awaitWith(dealer, "AI", FixTags.QUOTE_REQ_ID, venueRfq).getString(297)).isEqualTo("4");

        long left = System.nanoTime();
        ArtioFixTestClient back = client("ARTIOCLIENT3");
        otherDealer = back;
        LockSupport.parkNanos(Duration.ofMillis(1_000).toNanos());
        assertThat(System.nanoTime() - left).as("back within the 5 s the poller used to keep notices")
                .isLessThan(Duration.ofSeconds(5).toNanos());
        assertThat(back.capturedMessages()).as("no notice of the RFQ that ended while it was away")
                .noneMatch(m -> m.isSetField(FixTags.QUOTE_REQ_ID)
                        && venueRfq.equals(m.getString(FixTags.QUOTE_REQ_ID)));
    }

    /// AC-RFQ-42 (ADR 047: a requester's Cover is refused, BusinessMessageReject 380=0), AC-RFQ-70,
    /// AC-RFQ-71 (QuoteRespType 3 and 7 refused, the RFQ unchanged).
    @Test
    @DisplayName("a requesters cover expired or end is refused and the rfq goes on")
    void aRequestersCoverExpiredOrEndIsRefusedAndTheRfqGoesOn() {
        String quoteReqId = id("RT");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        dealer.send(quote(venueRfq, "RFQLIVE", id("Q"), "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);

        for (final int type : new int[] {4, 3, 7}) {
            requester.clearCaptured();
            requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(id("R" + type)).quoteReqId(quoteReqId)
                    .quoteId(shown).quoteRespType(type).build());
            FixView refused = requester.awaitMessage("j", TIMEOUT);
            assertThat(refused.getString(380)).as("QuoteRespType %d", type).isEqualTo("0");
        }
        hitAndAwaitFill(quoteReqId, shown);
    }

    // --- disconnects ---

    /// AC-RFQ-61: the sole dealer's disconnect once quoting has closed withdraws its quote, and the RFQ
    /// ends with nothing left to accept.
    @Test
    @DisplayName("the sole dealers disconnect after the close ends the rfq")
    void theSoleDealersDisconnectAfterTheCloseEndsTheRfq() {
        String quoteReqId = id("SOLE");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        long closes = System.nanoTime() + WINDOW_NANOS;
        otherDealer().send(quote(venueRfq, "RFQLIVE", id("S"), "12", null));
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        LockSupport.parkNanos(Math.max(0L, closes - System.nanoTime()));

        otherDealer().stop();
        otherDealer = null;

        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, shown).getString(297)).isEqualTo("6");
        assertThat(requester.awaitQuoteStatus(quoteReqId, "7", TIMEOUT).getString(FixTags.TEXT))
                .isEqualTo("No tradeable quotes remaining");
    }

    /// AC-RFQ-62: a dealer's disconnect once quoting has closed withdraws its quote; the requester
    /// may still accept another dealer's.
    @Test
    @DisplayName("a dealers disconnect after the close leaves the other quotes")
    void aDealersDisconnectAfterTheCloseLeavesTheOtherQuotes() {
        String quoteReqId = id("OTH");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        long closes = System.nanoTime() + WINDOW_NANOS;
        dealer.send(quote(venueRfq, "RFQLIVE", id("K"), "12", null));
        otherDealer().send(quote(venueRfq, "RFQLIVE", id("G"), "11", null));
        String kept = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        String gone = requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT);
        LockSupport.parkNanos(Math.max(0L, closes - System.nanoTime()));

        otherDealer().stop();
        otherDealer = null;
        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, gone).getString(297)).isEqualTo("6");

        hitAndAwaitFill(quoteReqId, kept);
    }

    /// AC-RFQ-97: the requester can accept only by a QuoteID it was shown; any other is refused with
    /// BusinessMessageReject 380=1 (api-contracts Refusals), and the RFQ goes on.
    @Test
    @DisplayName("an acceptance naming an unknown quote id is refused")
    void anAcceptanceNamingAnUnknownQuoteIdIsRefused() {
        String quoteReqId = id("UNK");
        String venueRfq = open(quoteReqId, "RFQW3", null);

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId("Q999999").quoteRespType(1).build());

        FixView refused = awaitWith(requester, "j", 379, respId);
        assertThat(refused.getString(380)).as("Unknown ID").isEqualTo("1");
        assertThat(refused.getString(FixTags.TEXT)).isEqualTo("Unknown QuoteID: Q999999");

        dealer.send(quote(venueRfq, "RFQW3", id("Q"), "12", null));
        hitAndAwaitFill(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT));
    }

    /// AC-RFQ-23: with `quote-type.default-value: INDICATIVE` a quote without QuoteType is shown as
    /// indicative (537=0) and cannot be accepted. T-0342: it is taken because the profile's
    /// `quote-type.request-default: INDICATIVE` lets a request without QuoteType take indicative
    /// quotes; the invitation says so (537=0).
    @Test
    @DisplayName("under an indicative default a quote without quote type is indicative")
    void underAnIndicativeDefaultAQuoteWithoutQuoteTypeIsIndicative() {
        String quoteReqId = id("IND");
        String venueRfq = open(quoteReqId, "RFQLIVE", null);
        assertThat(awaitWith(dealer, "R", FixTags.QUOTE_REQ_ID, venueRfq).getString(FixTags.QUOTE_TYPE))
                .as("the invitation: indicative quotes asked for").isEqualTo("0");
        dealer.send(ArtioQuoteBuilder.create().quoteReqId(venueRfq).quoteId(id("I")).symbol("RFQLIVE")
                .bidPx("1").offerPx("12").orderQty(100).build());
        String shown = requester.awaitPresentedQuoteId(quoteReqId, "12", TIMEOUT);
        assertThat(awaitWith(requester, "S", FixTags.QUOTE_ID, shown).getString(537)).isEqualTo("0");

        String respId = id("HIT");
        requester.send(ArtioQuoteResponseBuilder.create().quoteRespId(respId).quoteReqId(quoteReqId)
                .quoteId(shown).quoteRespType(1).build());

        assertThat(awaitWith(requester, "8", FixTags.CL_ORD_ID, respId).getString(FixTags.EXEC_TYPE))
                .as("refused").isEqualTo("8");
    }

    // --- QuoteStatusRequest ---

    /// AC-RFQ-93, AC-RFQ-94, AC-RFQ-95: with no instrument the request covers every RFQ of the
    /// session's; a QuoteID the session does not know, its own or another session's, is answered
    /// 297=9.
    @Test
    @DisplayName("a status request without filters covers every rfq and an unknown quote is not found")
    void aStatusRequestWithoutFiltersCoversEveryRfqAndAnUnknownQuoteIsNotFound() {
        String first = id("S1");
        String second = id("S2");
        String rfq1 = open(first, "RFQLIVE", null);
        String rfq2 = open(second, "RFQW3", null);
        String dealersOwn = id("D");
        dealer.send(quote(rfq1, "RFQLIVE", dealersOwn, "12", null));
        dealer.send(quote(rfq2, "RFQW3", id("E"), "13", null));
        String q1 = requester.awaitPresentedQuoteId(first, "12", TIMEOUT);
        String q2 = requester.awaitPresentedQuoteId(second, "13", TIMEOUT);

        String all = "SR-A-" + id("");
        QuoteStatusRequestEncoder everything = new QuoteStatusRequestEncoder();
        everything.quoteStatusReqID(all);
        requester.send(everything);
        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, q1).getString(649)).isEqualTo(all);
        assertThat(awaitWith(requester, "AI", FixTags.QUOTE_ID, q2).getString(649)).isEqualTo(all);

        String unknown = "SR-U-" + id("");
        requester.send(statusRequest(unknown, "RFQLIVE", "Q999999"));
        assertThat(awaitWith(requester, "AI", 649, unknown).getString(297)).isEqualTo("9");
        String others = "SR-O-" + id("");
        requester.send(statusRequest(others, "RFQLIVE", dealersOwn));
        assertThat(awaitWith(requester, "AI", 649, others).getString(297)).as("another session's QuoteID")
                .isEqualTo("9");
    }

    // --- the book ---

    /// AC-RFQ-48: an RFQ trade on an instrument that also trades on the book does not touch the book.
    @Test
    @DisplayName("an rfq trade leaves the book alone")
    void anRfqTradeLeavesTheBookAlone() {
        String resting = id("BOOK");
        dealer.send(ArtioNewOrderSingleBuilder.create().clOrdId(resting).symbol("RFQBOTH").side('2')
                .orderType('2').quantity("100").price("11").build(), resting);
        assertThat(dealer.awaitExecReport(resting, TIMEOUT).getString(FixTags.EXEC_TYPE)).isEqualTo("0");

        String quoteReqId = id("RB");
        String venueRfq = open(quoteReqId, "RFQBOTH", null);
        otherDealer().send(quote(venueRfq, "RFQBOTH", id("Q"), "11", null));
        hitAndAwaitFill(quoteReqId, requester.awaitPresentedQuoteId(quoteReqId, "11", TIMEOUT));

        String cancel = id("CXL");
        dealer.send(ArtioOrderCancelRequestBuilder.create().origClOrdId(resting).clOrdId(cancel).symbol("RFQBOTH")
                .side('2').build(), cancel);
        FixView cancelled = dealer.awaitExecReport(cancel, TIMEOUT);
        assertThat(cancelled.getString(FixTags.EXEC_TYPE)).as("the resting order was still open").isEqualTo("4");
        assertThat(cancelled.getString(14)).as("nothing of it traded").isEqualTo("0");
    }
}
